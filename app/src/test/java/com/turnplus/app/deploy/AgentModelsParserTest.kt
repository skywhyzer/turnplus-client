package com.turnplus.app.deploy

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Разбор JSON-ответов turnplus-agent ([parseAgentServicesInfo], [parseAgentRealityInfo],
 * [parseAgentRotateResult], [parseAgentUpdatesInfo], [parseUnifiedAccessItem],
 * [parseUnifiedAccessList]).
 *
 * Формы JSON — контракт серверного Admin API агента (`internal/adminapi/agentapi.go`):
 * snake_case-ключи, список доступов в поле `accesses`, DELETE отвечает `{"ok":true}`.
 * Тесты JVM-ные: org.json подключён как testImplementation (android.jar stub не используется).
 */
class AgentModelsParserTest {

    @Test
    fun servicesResponseParsesModeServicesAndTask() {
        val json = JSONObject(
            """
            {
              "mode": "combo",
              "services": [
                {
                  "name": "turnplus-server",
                  "active": true,
                  "enabled": true,
                  "version": "0.3.0",
                  "uptime_sec": 10800,
                  "mem_bytes": 10485760
                },
                {
                  "name": "sing-box",
                  "active": false,
                  "enabled": true,
                  "version": "1.11.4",
                  "uptime_sec": 0,
                  "mem_bytes": 0
                }
              ],
              "task": {
                "kind": "install",
                "target": "reality",
                "state": "running",
                "detail": "Скачиваем модуль",
                "updated_at": 1700000000
              }
            }
            """.trimIndent(),
        )

        val info = parseAgentServicesInfo(json)
        assertEquals("combo", info.mode)
        assertEquals(2, info.services.size)

        val turnplus = info.services.first { it.name == "turnplus-server" }
        assertTrue(turnplus.active)
        assertTrue(turnplus.enabled)
        assertEquals("0.3.0", turnplus.version)
        assertEquals(10800L, turnplus.uptimeSec)
        assertEquals(10485760L, turnplus.memBytes)

        val singBox = info.services.first { it.name == "sing-box" }
        assertFalse(singBox.active)
        assertTrue(singBox.enabled)
        assertEquals("1.11.4", singBox.version)

        val task = info.task
        assertEquals("install", task?.kind)
        assertEquals("reality", task?.target)
        assertEquals("running", task?.state)
        assertEquals("Скачиваем модуль", task?.detail)
        assertEquals(1700000000L, task?.updatedAt)
    }

    @Test
    fun servicesResponseWithoutTaskYieldsNullTask() {
        val info = parseAgentServicesInfo(JSONObject("""{"mode":"reality","services":[],"task":null}"""))
        assertEquals("reality", info.mode)
        assertTrue(info.services.isEmpty())
        assertNull(info.task)
    }

    @Test
    fun realityResponseParsed() {
        val json = JSONObject(
            """
            {
              "installed": true,
              "active": true,
              "version": "1.8.0",
              "sni": "google.com",
              "public_key": "xYzPublicKey",
              "short_id": "ab12cd34",
              "port": 443,
              "users_count": 2,
              "config_ok": true,
              "candidates": [
                {"host": "google.com", "pool": "global"},
                {"host": "mail.ru", "pool": "ru"}
              ]
            }
            """.trimIndent(),
        )
        val info = parseAgentRealityInfo(json)
        assertTrue(info.installed)
        assertTrue(info.active)
        assertEquals("1.8.0", info.version)
        assertEquals("google.com", info.sni)
        assertEquals("xYzPublicKey", info.publicKey)
        assertEquals("ab12cd34", info.shortId)
        assertEquals(443, info.port)
        assertEquals(2, info.usersCount)
        assertTrue(info.configOk)
        assertEquals(2, info.candidates.size)
        assertEquals("google.com", info.candidates[0].host)
        assertEquals("global", info.candidates[0].pool)
        assertEquals("mail.ru", info.candidates[1].host)
        assertEquals("ru", info.candidates[1].pool)
    }

    @Test
    fun realityResponseWithoutCandidatesIsSafe() {
        val info = parseAgentRealityInfo(JSONObject("""{"installed":true,"sni":"google.com","config_ok":true}"""))
        assertTrue(info.candidates.isEmpty())
    }

    @Test
    fun rotateSniResponseParsesProbedList() {
        val json = JSONObject(
            """
            {
              "ok": true,
              "sni": "google.com",
              "pool": "global",
              "in_pool": true,
              "applied": true,
              "probed": [
                {"host":"google.com","pool":"global","tls13":true,"h2":true,"x25519":true,"rtt_ms":41},
                {"host":"www.microsoft.com","pool":"global","tls13":true,"h2":false,"x25519":true,"rtt_ms":88},
                {"host":"mail.ru","pool":"ru","tls13":false,"h2":false,"x25519":false,"rtt_ms":3000,"err":"dial timeout"}
              ]
            }
            """.trimIndent(),
        )
        val result = parseAgentRotateResult(json)
        assertTrue(result.ok)
        assertEquals("google.com", result.sni)
        assertTrue(result.applied)
        assertEquals("global", result.pool)
        assertTrue(result.inPool)
        assertEquals(3, result.probed.size)

        val best = result.probed[0]
        assertEquals("google.com", best.host)
        assertEquals("global", best.pool)
        assertTrue(best.tls13)
        assertTrue(best.h2)
        assertTrue(best.x25519)
        assertEquals(41, best.rttMs)
        assertEquals("", best.error)

        val failed = result.probed[2]
        assertFalse(failed.tls13)
        assertEquals("ru", failed.pool)
        assertEquals("dial timeout", failed.error)
    }

    @Test
    fun rotateSniProbeErrorFieldParsesServerKeyAndAlias() {
        // Реальный провод: поле ошибки пробы — "err" (json:"err,omitempty" в
        // agent.SNIProbe); у успешных проб ключа на проводе нет вовсе.
        val serverForm = parseAgentRotateResult(
            JSONObject(
                """
                {
                  "ok": true,
                  "sni": "a.com",
                  "applied": true,
                  "probed": [
                    {"host":"a.com","pool":"global","tls13":true,"h2":true,"x25519":true,"rtt_ms":10},
                    {"host":"b.com","pool":"ru","tls13":false,"h2":false,"x25519":false,"rtt_ms":3000,"err":"dial timeout"}
                  ]
                }
                """.trimIndent(),
            ),
        )
        assertEquals("", serverForm.probed[0].error)
        assertEquals("dial timeout", serverForm.probed[1].error)
        // Алиас "error" тоже принимается (устойчивость к вариациям ответа).
        val aliasForm = parseAgentRotateResult(
            JSONObject(
                """
                {
                  "ok": true,
                  "sni": "a.com",
                  "applied": true,
                  "probed": [
                    {"host":"a.com","tls13":false,"h2":false,"x25519":false,"rtt_ms":0,"error":"reset"}
                  ]
                }
                """.trimIndent(),
            ),
        )
        assertEquals("reset", aliasForm.probed[0].error)
    }

    @Test
    fun rotateSniResponseWithoutPoolFieldsIsSafe() {
        // Старый сервер 0.3.0: полей pool/in_pool нет — дефолты безопасные.
        val result = parseAgentRotateResult(
            JSONObject(
                """
                {
                  "ok": true,
                  "sni": "google.com",
                  "applied": true,
                  "probed": [
                    {"host":"google.com","tls13":true,"h2":true,"x25519":true,"rtt_ms":30,"error":""}
                  ]
                }
                """.trimIndent(),
            ),
        )
        assertTrue(result.ok)
        assertEquals("", result.pool)
        assertFalse(result.inPool)
        assertEquals("", result.probed[0].pool)
    }

    @Test
    fun updatesResponseParsesTargetsAndTask() {
        val json = JSONObject(
            """
            {
              "targets": {
                "turnplus-server": {"installed": "0.3.0", "latest": "0.3.1", "update_available": true},
                "sing-box": {"installed": "1.11.4", "latest": "1.11.4", "update_available": false}
              },
              "task": {"kind":"update","target":"turnplus-server","state":"done","detail":"","updated_at":1700000100}
            }
            """.trimIndent(),
        )
        val info = parseAgentUpdatesInfo(json)
        assertEquals(2, info.targets.size)

        val turnplus = info.targets.getValue("turnplus-server")
        assertEquals("0.3.0", turnplus.installed)
        assertEquals("0.3.1", turnplus.latest)
        assertTrue(turnplus.updateAvailable)

        val singBox = info.targets.getValue("sing-box")
        assertEquals("1.11.4", singBox.installed)
        assertEquals("1.11.4", singBox.latest)
        assertFalse(singBox.updateAvailable)

        assertEquals("update", info.task?.kind)
        assertEquals("turnplus-server", info.task?.target)
        assertEquals("done", info.task?.state)
    }

    @Test
    fun updatesResponseWithoutTaskAndTargetsIsSafe() {
        val info = parseAgentUpdatesInfo(JSONObject("""{"targets":{},"task":null}"""))
        assertTrue(info.targets.isEmpty())
        assertNull(info.task)
    }

    @Test
    fun accessListResponseParsed() {
        val json = JSONObject(
            """
            {
              "accesses": [
                {
                  "id": "acc-1",
                  "password": "tp_secret",
                  "uuid": "11111111-2222-3333-4444-555555555555",
                  "label": "Друг",
                  "expires_at": 1767225600,
                  "wdtt_uri": "qwdtt://config?peer=185.10.20.30:56000&pass=tp_secret",
                  "vless_uri": "vless://11111111-2222-3333-4444-555555555555@185.10.20.30:443?security=reality",
                  "turnplus": true,
                  "reality": true
                },
                {
                  "id": "acc-2",
                  "password": "",
                  "uuid": "99999999-8888-7777-6666-555555555555",
                  "label": "Reality only",
                  "expires_at": 0,
                  "wdtt_uri": "",
                  "vless_uri": "vless://99999999-8888-7777-6666-555555555555@185.10.20.30:443",
                  "turnplus": false,
                  "reality": true
                }
              ]
            }
            """.trimIndent(),
        )
        val list = parseUnifiedAccessList(json)
        assertEquals(2, list.size)

        val first = list[0]
        assertEquals("acc-1", first.id)
        assertEquals("tp_secret", first.password)
        assertEquals("11111111-2222-3333-4444-555555555555", first.uuid)
        assertEquals("Друг", first.label)
        assertEquals(1767225600L, first.expiresAt)
        assertTrue(first.wdttUri.startsWith("qwdtt://"))
        assertTrue(first.vlessUri.startsWith("vless://"))
        assertTrue(first.turnplus)
        assertTrue(first.reality)

        val second = list[1]
        assertFalse(second.turnplus)
        assertTrue(second.reality)
        assertEquals(0L, second.expiresAt)
        assertEquals("", second.wdttUri)
    }

    @Test
    fun accessListEmptyResponseYieldsEmptyList() {
        assertTrue(parseUnifiedAccessList(JSONObject("""{"accesses":[]}""")).isEmpty())
    }

    @Test
    fun singleAccessResponseParsed() {
        val json = JSONObject(
            """
            {
              "id": "acc-3",
              "password": "tp_new",
              "uuid": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
              "label": "Ноутбук",
              "expires_at": 0,
              "wdtt_uri": "qwdtt://config?peer=185.10.20.30:56000&pass=tp_new",
              "vless_uri": "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@185.10.20.30:443",
              "turnplus": true,
              "reality": true
            }
            """.trimIndent(),
        )
        val item = parseUnifiedAccessItem(json)
        assertEquals("acc-3", item.id)
        assertEquals("Ноутбук", item.label)
        assertEquals(0L, item.expiresAt)
        assertTrue(item.turnplus)
        assertTrue(item.reality)
        assertTrue(item.wdttUri.startsWith("qwdtt://"))
        assertTrue(item.vlessUri.startsWith("vless://"))
    }

    @Test
    fun deleteResponseHasNoAccessList() {
        // DELETE /admin/access/{id} отвечает {"ok":true} — списка доступов в нём нет.
        val parsed = runCatching { parseUnifiedAccessList(JSONObject("""{"ok":true}""")) }.getOrNull()
        assertTrue(parsed == null || parsed.isEmpty())
    }
}
