// TURNPLUS Client — экран приветствия и мини-инструкция при первом запуске.
// Показывается один раз (пока AppSettings.onboardingDone == false) в формате «Далее → Далее → Ок».
package com.turnplus.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private data class OnboardingBullet(
    val title: String,
    val description: String,
)

private data class OnboardingStep(
    val icon: ImageVector,
    val badge: String,
    val title: String,
    val subtitle: String,
    val bullets: List<OnboardingBullet>,
)

private val ONBOARDING_STEPS = listOf(
    OnboardingStep(
        icon = Icons.Outlined.Bolt,
        badge = "Добро пожаловать",
        title = "TURNPLUS Client",
        subtitle = "Быстрый VPN и WDTT-туннель через TURN для работы даже при строгих белых списках.",
        bullets = listOf(
            OnboardingBullet(
                title = "Оптимальный старт из коробки",
                description = "По умолчанию включены Raw TUN, быстрый режим без DTLS и 9 параллельных потоков.",
            ),
            OnboardingBullet(
                title = "Два движка в одном приложении",
                description = "Поддерживаются профили WDTT (qwdtt://), а также VLESS и Hysteria2.",
            ),
            OnboardingBullet(
                title = "Свой сервер за пару минут",
                description = "Карточка «Свой сервер (Деплой)» во вкладке «Меню» разворачивает turnplus-server на вашем VPS по SSH прямо с телефона.",
            ),
        ),
    ),
    OnboardingStep(
        icon = Icons.Outlined.PhoneInTalk,
        badge = "Шаг 1 • Подключение",
        title = "Сервер и «Мои VK-звонки»",
        subtitle = "Подключите готовый профиль или создайте собственный отказоустойчивый пул звонков.",
        bullets = listOf(
            OnboardingBullet(
                title = "1. Добавьте сервер",
                description = "Вставьте ссылку qwdtt:// или подписку во вкладке «Меню», либо разверните свой VPS.",
            ),
            OnboardingBullet(
                title = "2. Настройте «Мои VK-звонки»",
                description = "Войдите в свой аккаунт VK (официальный вход без пароля), нажмите «Создать 5 звонков» и включите пул.",
            ),
            OnboardingBullet(
                title = "3. Автопереключение при лимитах",
                description = "Если на текущем звонке исчерпан лимит TURN, клиент автоматически переключится на следующий из пула.",
            ),
        ),
    ),
    OnboardingStep(
        icon = Icons.Outlined.Tune,
        badge = "Шаг 2 • Старт",
        title = "БС-исключения и запуск",
        subtitle = "Всё готово к работе — осталось выбрать режим исключений и нажать «Подключить».",
        bullets = listOf(
            OnboardingBullet(
                title = "Исключения белых списков (БС)",
                description = "В «Настройки → Общие» можно исключить БС-домены (Госуслуги, VK, Яндекс, банки, маркетплейсы), чтобы они шли напрямую.",
            ),
            OnboardingBullet(
                title = "Тонкая настройка потоков",
                description = "В «Настройки → WDTT» при желании можно менять число воркеров (9 / 18 / 27 / 36) и транспорт.",
            ),
            OnboardingBullet(
                title = "Разрешение Android VPN",
                description = "Нажмите «Ок», выберите сервер во вкладке «Подключение» и подтвердите системный запрос на создание VPN.",
            ),
        ),
    ),
)

@Composable
fun OnboardingScreen(
    onFinish: () -> Unit,
) {
    var stepIndex by rememberSaveable { mutableIntStateOf(0) }
    val steps = ONBOARDING_STEPS
    val current = steps[stepIndex]
    val isLast = stepIndex == steps.lastIndex

    BackHandler(enabled = stepIndex > 0) {
        stepIndex -= 1
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = "${stepIndex + 1} / ${steps.size}  •  ${current.badge}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                TextButton(onClick = onFinish) {
                    Text("Пропустить")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            AnimatedContent(
                targetState = stepIndex,
                modifier = Modifier.weight(1f),
                label = "onboarding_step",
            ) { targetIndex ->
                val step = steps[targetIndex]
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(modifier = Modifier.height(12.dp))

                    Surface(
                        modifier = Modifier.size(72.dp),
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = step.icon,
                                contentDescription = step.title,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(36.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))

                    Text(
                        text = step.title,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
                        text = step.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(modifier = Modifier.height(24.dp))

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            step.bullets.forEach { bullet ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.CheckCircle,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.tertiary,
                                        modifier = Modifier
                                            .padding(top = 2.dp)
                                            .size(18.dp),
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = bullet.title,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = bullet.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                steps.indices.forEach { idx ->
                    val selected = idx == stepIndex
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .height(8.dp)
                            .width(if (selected) 24.dp else 8.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                            ),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (stepIndex > 0) {
                    OutlinedButton(
                        onClick = { stepIndex -= 1 },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                    ) {
                        Text("Назад")
                    }
                }

                Button(
                    onClick = {
                        if (isLast) {
                            onFinish()
                        } else {
                            stepIndex += 1
                        }
                    },
                    modifier = Modifier
                        .weight(if (stepIndex > 0) 1.4f else 1f)
                        .height(48.dp),
                ) {
                    Text(if (isLast) "Ок" else "Далее")
                }
            }
        }
    }
}
