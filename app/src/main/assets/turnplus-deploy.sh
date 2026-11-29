#!/usr/bin/env bash
# ==============================================================================
#  TURNPLUS Server Engine — Universal VPS Installer / Updater
#  Supports: Debian 11+, Ubuntu 20.04+, RHEL/Rocky/Alma/Fedora, Arch Linux
# ==============================================================================
set -uo pipefail
trap 'rm -f /tmp/turnplus-admin.token /tmp/turnplus-main.password /tmp/turnplus-server.tmp' EXIT

readonly SCRIPT_VERSION="1.0"
readonly LOG_FILE="/var/log/turnplus-install.log"
readonly SERVICE_NAME="turnplus-server"
readonly BIN_PATH="/usr/local/bin/turnplus-server"
readonly CONFIG_DIR="/etc/turnplus"
readonly WG_IFACE="wdtt0"
readonly RAW_IFACE="wdttraw0"
readonly IPT_COMMENT="TURNPLUS_MANAGED"

readonly DTLS_PORT="${TURNPLUS_DTLS_PORT:-56000}"
readonly WG_PORT="${TURNPLUS_WG_PORT:-56001}"
readonly ADMIN_PORT="${TURNPLUS_ADMIN_PORT:-56002}"
readonly DIRECT_PORT="${TURNPLUS_DIRECT_PORT:-56002}"
readonly RAW_PORT="${TURNPLUS_RAW_PORT:-56003}"
readonly SSH_PORT="${TURNPLUS_SSH_PORT:-22}"
readonly DNS_SERVERS="${TURNPLUS_DNS_SERVERS:-1.1.1.1,1.0.0.1}"
readonly PUBLIC_HOST="${TURNPLUS_PUBLIC_HOST:-}"
readonly SERVER_NAME="${TURNPLUS_SERVER_NAME:-}"
readonly DEFAULT_VK_HASH="${TURNPLUS_VK_HASH:-}"
readonly BINARY_URL="${TURNPLUS_BINARY_URL:-}"

log_info()  { echo "[OK] $*" | tee -a "$LOG_FILE"; }
log_warn()  { echo "[!]  $*" | tee -a "$LOG_FILE"; }
log_error() { echo "[ERR] $*" | tee -a "$LOG_FILE"; }
die()       { log_error "$*"; echo "TURNPLUS_ERROR|$*"; exit 1; }
prog()      { echo "TURNPLUS_PROGRESS|$1|$2"; }

validate_port() {
    local name="$1" val="$2"
    case "$val" in
        ''|*[!0-9]*) die "$name must be 1..65535 (got '$val')" ;;
    esac
    if [ "$val" -lt 1 ] || [ "$val" -gt 65535 ]; then
        die "$name out of range 1..65535 (got '$val')"
    fi
}

check_root() {
    if [ "$(id -u)" -ne 0 ]; then
        die "Installer must run as root (use root user or sudo)"
    fi
}

detect_arch() {
    local raw
    raw="$(uname -m)"
    case "$raw" in
        x86_64|amd64)   echo "amd64" ;;
        aarch64|arm64)  echo "arm64" ;;
        *) die "Unsupported CPU architecture: $raw (supported: x86_64/amd64, aarch64/arm64)" ;;
    esac
}

OS_ID=""
PKG_MGR=""

detect_os() {
    [ -f /etc/os-release ] || die "/etc/os-release not found"
    . /etc/os-release
    OS_ID="${ID:-unknown}"
    case "$OS_ID" in
        ubuntu|debian|linuxmint|pop)        PKG_MGR="apt" ;;
        centos|rhel|rocky|almalinux|oracle) PKG_MGR="yum"; command -v dnf >/dev/null 2>&1 && PKG_MGR="dnf" ;;
        fedora)                             PKG_MGR="dnf" ;;
        arch|manjaro|endeavouros)           PKG_MGR="pacman" ;;
        alpine)                             PKG_MGR="apk" ;;
        *) die "Unsupported distro: $OS_ID" ;;
    esac
    log_info "OS: ${PRETTY_NAME:-$OS_ID} ($PKG_MGR)"
}

install_prerequisites() {
    prog 0.12 "Установка зависимостей..."
    case "$PKG_MGR" in
        apt)
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -y >>"$LOG_FILE" 2>&1 || true
            apt-get install -y -qq ca-certificates curl openssl iproute2 iptables procps psmisc >>"$LOG_FILE" 2>&1 || true
            ;;
        dnf|yum)
            $PKG_MGR install -y ca-certificates curl openssl iproute iptables procps-ng psmisc >>"$LOG_FILE" 2>&1 || true
            ;;
        pacman)
            pacman -Sy --noconfirm --needed ca-certificates curl openssl iproute2 iptables procps-ng psmisc >>"$LOG_FILE" 2>&1 || true
            ;;
        apk)
            apk add --no-cache bash ca-certificates curl openssl iproute2 iptables procps >>"$LOG_FILE" 2>&1 || true
            ;;
    esac
    command -v ip >/dev/null 2>&1 || die "'ip' command not found"
    command -v openssl >/dev/null 2>&1 || die "'openssl' command not found"
    command -v systemctl >/dev/null 2>&1 || die "'systemctl' not found (systemd required)"
}

detect_wan_interface() {
    local iface=""
    iface=$(ip route show default 2>/dev/null | head -1 | awk '{for(i=1;i<=NF;i++) if($i=="dev") print $(i+1)}')
    [ -z "$iface" ] && iface=$(ip -4 addr show scope global 2>/dev/null | awk '/inet /{print $NF}' | head -1)
    [ -z "$iface" ] && iface=$(ls /sys/class/net/ 2>/dev/null | grep -v lo | head -1)
    echo "$iface"
}

setup_sysctl() {
    prog 0.25 "Настройка сети и BBR..."
    mkdir -p /etc/sysctl.d
    cat > /etc/sysctl.d/99-turnplus.conf << 'SYSEOF'
net.ipv4.ip_forward = 1
net.ipv4.tcp_mtu_probing = 1
net.core.default_qdisc = fq
net.ipv4.tcp_congestion_control = bbr
net.core.rmem_max = 16777216
net.core.wmem_max = 16777216
SYSEOF
    modprobe tcp_bbr 2>/dev/null || true
    sysctl -p /etc/sysctl.d/99-turnplus.conf >/dev/null 2>&1 || echo 1 > /proc/sys/net/ipv4/ip_forward 2>/dev/null || true
}

fw_add_rule() {
    local table="$1"; shift
    if [ "$table" = "filter" ]; then
        iptables -C "$@" 2>/dev/null || iptables -I "$@" 2>/dev/null || true
    else
        iptables -t "$table" -C "$@" 2>/dev/null || iptables -t "$table" -I "$@" 2>/dev/null || true
    fi
}

setup_firewall() {
    prog 0.40 "Настройка firewall и NAT..."
    command -v iptables >/dev/null 2>&1 || { log_warn "iptables not found, skipping firewall rules"; return 0; }

    fw_add_rule filter INPUT -p tcp --dport "$SSH_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT
    fw_add_rule filter INPUT -p udp --dport "$DTLS_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT
    fw_add_rule filter INPUT -p tcp --dport "$DTLS_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT
    fw_add_rule filter INPUT -p tcp --dport "$ADMIN_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT
    [ -n "$DIRECT_PORT" ] && fw_add_rule filter INPUT -p udp --dport "$DIRECT_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT
    [ -n "$RAW_PORT" ] && fw_add_rule filter INPUT -p udp --dport "$RAW_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT

    # Restrict internal WireGuard UDP port to loopback only
    fw_add_rule filter INPUT -i lo -p udp --dport "$WG_PORT" -m comment --comment "$IPT_COMMENT" -j ACCEPT
    fw_add_rule filter INPUT ! -i lo -p udp --dport "$WG_PORT" -m comment --comment "$IPT_COMMENT" -j DROP

    local wan
    wan="$(detect_wan_interface)"
    if [ -n "$wan" ]; then
        for subnet in "10.66.0.0/16" "10.70.0.0/16"; do
            fw_add_rule nat POSTROUTING -s "$subnet" -o "$wan" -m comment --comment "$IPT_COMMENT" -j MASQUERADE
            fw_add_rule mangle FORWARD -s "$subnet" -p tcp -m tcp --tcp-flags SYN,RST SYN -m comment --comment "$IPT_COMMENT" -j TCPMSS --clamp-mss-to-pmtu
            fw_add_rule mangle FORWARD -d "$subnet" -p tcp -m tcp --tcp-flags SYN,RST SYN -m comment --comment "$IPT_COMMENT" -j TCPMSS --clamp-mss-to-pmtu
        done
        fw_add_rule filter FORWARD -i "$WG_IFACE" -m comment --comment "$IPT_COMMENT" -j ACCEPT
        fw_add_rule filter FORWARD -o "$WG_IFACE" -m comment --comment "$IPT_COMMENT" -j ACCEPT
        fw_add_rule filter FORWARD -i "$RAW_IFACE" -m comment --comment "$IPT_COMMENT" -j ACCEPT
        fw_add_rule filter FORWARD -o "$RAW_IFACE" -m comment --comment "$IPT_COMMENT" -j ACCEPT
        log_info "NAT configured on WAN=$wan"
    fi
}

install_binary() {
    local arch="$1"
    prog 0.55 "Установка turnplus-server ($arch)..."

    if [ -s /tmp/turnplus-server ]; then
        chmod +x /tmp/turnplus-server
        install -m 0755 /tmp/turnplus-server "$BIN_PATH"
        rm -f /tmp/turnplus-server
        log_info "Installed binary from uploaded /tmp/turnplus-server"
        return 0
    fi

    if [ -n "$BINARY_URL" ]; then
        local url="${BINARY_URL//\{arch\}/$arch}"
        log_info "Downloading binary from $url"
        if command -v curl >/dev/null 2>&1; then
            curl -fL --retry 3 --connect-timeout 15 -o /tmp/turnplus-server.tmp "$url" >>"$LOG_FILE" 2>&1 || die "Failed to download binary from $url"
        elif command -v wget >/dev/null 2>&1; then
            wget -q -O /tmp/turnplus-server.tmp "$url" >>"$LOG_FILE" 2>&1 || die "Failed to download binary from $url"
        else
            die "Neither curl nor wget found to download binary"
        fi
        [ -s /tmp/turnplus-server.tmp ] || die "Downloaded binary is empty"
        chmod +x /tmp/turnplus-server.tmp
        install -m 0755 /tmp/turnplus-server.tmp "$BIN_PATH"
        rm -f /tmp/turnplus-server.tmp
        log_info "Downloaded and installed $BIN_PATH"
        return 0
    fi

    if [ -x "$BIN_PATH" ]; then
        log_info "Using existing $BIN_PATH"
        return 0
    fi

    die "No binary found in /tmp/turnplus-server and TURNPLUS_BINARY_URL is empty"
}

setup_config_and_secrets() {
    prog 0.70 "Настройка ключей и TLS..."
    mkdir -p "$CONFIG_DIR"
    chmod 0700 "$CONFIG_DIR"

    # Migrate legacy passwords.json if upgrading from wdtt
    if [ ! -f "$CONFIG_DIR/access.json" ] && [ -f "/etc/wdtt/passwords.json" ]; then
        cp /etc/wdtt/passwords.json "$CONFIG_DIR/access.json"
        chmod 0600 "$CONFIG_DIR/access.json"
        log_info "Migrated /etc/wdtt/passwords.json -> $CONFIG_DIR/access.json"
    fi

    [ -s /tmp/turnplus-main.password ] || die "Owner password file /tmp/turnplus-main.password missing"
    install -m 0600 /tmp/turnplus-main.password "$CONFIG_DIR/main.password"
    rm -f /tmp/turnplus-main.password

    [ -s /tmp/turnplus-admin.token ] || die "Admin token file /tmp/turnplus-admin.token missing"
    install -m 0600 /tmp/turnplus-admin.token "$CONFIG_DIR/admin.token"
    rm -f /tmp/turnplus-admin.token

    if [ ! -s "$CONFIG_DIR/admin.crt" ] || [ ! -s "$CONFIG_DIR/admin.key" ]; then
        openssl req -x509 -newkey rsa:2048 -sha256 -nodes -days 3650 \
            -keyout "$CONFIG_DIR/admin.key" \
            -out "$CONFIG_DIR/admin.crt" \
            -subj "/CN=turnplus-admin" >/dev/null 2>&1 || die "Failed to generate Admin TLS certificate"
    fi
    chmod 0600 "$CONFIG_DIR/admin.key" "$CONFIG_DIR/admin.crt"

    local pin
    pin=$(openssl x509 -in "$CONFIG_DIR/admin.crt" -outform DER | openssl dgst -sha256 -binary | openssl base64 -A)
    [ -n "$pin" ] || die "Failed to compute TLS certificate pin"
    echo "TURNPLUS_ADMIN_PIN|sha256/$pin"
}

setup_systemd_service() {
    prog 0.82 "Настройка systemd сервиса..."
    # Stop legacy wdtt service if present to avoid port/interface conflicts
    if systemctl list-unit-files wdtt.service >/dev/null 2>&1; then
        systemctl stop wdtt 2>/dev/null || true
        systemctl disable wdtt 2>/dev/null || true
    fi

    local extra_args=""
    [ -n "$DIRECT_PORT" ] && extra_args="$extra_args -listen-direct 0.0.0.0:${DIRECT_PORT}"
    [ -n "$RAW_PORT" ] && extra_args="$extra_args -listen-raw 0.0.0.0:${RAW_PORT}"
    [ -n "$PUBLIC_HOST" ] && extra_args="$extra_args -public-host ${PUBLIC_HOST}"
    [ -n "$SERVER_NAME" ] && extra_args="$extra_args -name ${SERVER_NAME}"
    [ -n "$DEFAULT_VK_HASH" ] && extra_args="$extra_args -vk-hash ${DEFAULT_VK_HASH}"

    cat > "/etc/systemd/system/${SERVICE_NAME}.service" << SVCEOF
[Unit]
Description=TURNPLUS Server Engine
After=network.target network-online.target
Wants=network-online.target

[Service]
Type=simple
ExecStartPre=-/usr/bin/env bash -c "ip link del ${WG_IFACE} 2>/dev/null || true; ip link del ${RAW_IFACE} 2>/dev/null || true"
ExecStart=${BIN_PATH} -listen 0.0.0.0:${DTLS_PORT} -wg-port ${WG_PORT} -config-dir ${CONFIG_DIR} -password-file ${CONFIG_DIR}/main.password -dns ${DNS_SERVERS} -admin-listen 0.0.0.0:${ADMIN_PORT} -admin-token-file ${CONFIG_DIR}/admin.token -admin-cert ${CONFIG_DIR}/admin.crt -admin-key ${CONFIG_DIR}/admin.key${extra_args}
Restart=always
RestartSec=3
LimitNOFILE=65535
UMask=0077

[Install]
WantedBy=multi-user.target
SVCEOF

    systemctl daemon-reload
    systemctl unmask "$SERVICE_NAME" >/dev/null 2>&1 || true
    systemctl enable "$SERVICE_NAME" >/dev/null 2>&1 || true
}

start_service() {
    prog 0.92 "Запуск сервера..."
    systemctl restart "$SERVICE_NAME"
    sleep 2
    local status
    status=$(systemctl is-active "$SERVICE_NAME" 2>/dev/null || echo "unknown")
    if [ "$status" != "active" ]; then
        journalctl -u "$SERVICE_NAME" -n 20 --no-pager 2>/dev/null || true
        die "Service $SERVICE_NAME failed to start (status=$status)"
    fi

    local dk
    dk=$(journalctl -u "$SERVICE_NAME" -n 40 --no-pager 2>/dev/null | sed -n 's/.*\[DIAG\] Key ready (dk=\([^)]*\)).*/\1/p' | tail -n 1 || true)
    if [ -n "$dk" ]; then
        echo "TURNPLUS_DIAG_KEY|$dk"
    fi

    local srv_ver
    srv_ver=$("$BIN_PATH" -version 2>/dev/null | awk '{print $2}' || true)
    if [ -n "$srv_ver" ]; then
        echo "TURNPLUS_VERSION|$srv_ver"
    fi

    prog 1.0 "Готово!"
    echo "TURNPLUS_DEPLOY_OK"
}

do_status() {
    local svc_state="inactive"
    systemctl is-active "$SERVICE_NAME" >/dev/null 2>&1 && svc_state="active"
    local ver="missing"
    [ -x "$BIN_PATH" ] && ver=$("$BIN_PATH" -version 2>/dev/null || echo "installed")
    echo "TURNPLUS_STATUS|service=$svc_state|version=$ver|arch=$(detect_arch)"
}

do_uninstall() {
    prog 0.20 "Остановка сервиса..."
    systemctl stop "$SERVICE_NAME" 2>/dev/null || true
    systemctl disable "$SERVICE_NAME" 2>/dev/null || true
    rm -f "/etc/systemd/system/${SERVICE_NAME}.service"
    systemctl daemon-reload 2>/dev/null || true
    pkill -x "$SERVICE_NAME" 2>/dev/null || true
    ip link del "$WG_IFACE" 2>/dev/null || true
    ip link del "$RAW_IFACE" 2>/dev/null || true

    prog 0.60 "Очистка правил и файлов..."
    if command -v iptables >/dev/null 2>&1; then
        for table in filter nat mangle; do
            iptables -t "$table" -S 2>/dev/null | grep "$IPT_COMMENT" | sed 's/^-A /-D /' | while read -r rule; do
                iptables -t "$table" $rule 2>/dev/null || true
            done
        done
    fi
    rm -f "$BIN_PATH" /etc/sysctl.d/99-turnplus.conf
    prog 1.0 "Удалено"
    echo "TURNPLUS_UNINSTALL_OK"
}

main() {
    local action="${1:-install}"
    check_root
    mkdir -p "$(dirname "$LOG_FILE")"
    echo "=== TURNPLUS Installer v${SCRIPT_VERSION} ($(date)) action=$action ===" >> "$LOG_FILE"

    case "$action" in
        status|--status|-s)
            do_status
            ;;
        uninstall|--uninstall|-u)
            do_uninstall
            ;;
        install|--install|-i|*)
            validate_port "TURNPLUS_DTLS_PORT" "$DTLS_PORT"
            validate_port "TURNPLUS_WG_PORT" "$WG_PORT"
            validate_port "TURNPLUS_ADMIN_PORT" "$ADMIN_PORT"
            [ -n "$DIRECT_PORT" ] && validate_port "TURNPLUS_DIRECT_PORT" "$DIRECT_PORT"
            [ -n "$RAW_PORT" ] && validate_port "TURNPLUS_RAW_PORT" "$RAW_PORT"
            validate_port "TURNPLUS_SSH_PORT" "$SSH_PORT"

            local arch
            arch="$(detect_arch)"
            echo "TURNPLUS_ARCH|$arch"
            detect_os
            install_prerequisites
            setup_sysctl
            setup_firewall
            install_binary "$arch"
            setup_config_and_secrets
            setup_systemd_service
            start_service
            ;;
    esac
}

main "$@"
