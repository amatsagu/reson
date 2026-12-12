package com.amatsagu.reson.ui.components

import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Subscriptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.amatsagu.reson.R
import com.amatsagu.reson.model.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

private val ChannelDangerRed = Color(0xFFE53935)
private const val UNFOLLOW_HOLD_GRACE_MS = 180L
private const val UNFOLLOW_HOLD_FILL_MS = 4820
private const val UNFOLLOW_VIBRATION_STEPS = 24
private const val UNFOLLOW_MIN_AMPLITUDE = 18
private const val UNFOLLOW_MAX_RAMP_AMPLITUDE = 235
private const val UNFOLLOW_CONFIRM_VIBRATION_MS = 110L
private const val UNFOLLOW_FALLBACK_VIBRATION_MS = 180L

private fun buildRampVibrationEffect(): VibrationEffect {
    val stepMs = (UNFOLLOW_HOLD_FILL_MS / UNFOLLOW_VIBRATION_STEPS).toLong()
    val timings = LongArray(UNFOLLOW_VIBRATION_STEPS) { stepMs }
    timings[UNFOLLOW_VIBRATION_STEPS - 1] += (UNFOLLOW_HOLD_FILL_MS - stepMs * UNFOLLOW_VIBRATION_STEPS)
    val amplitudes = IntArray(UNFOLLOW_VIBRATION_STEPS) { index ->
        val t = index.toFloat() / (UNFOLLOW_VIBRATION_STEPS - 1).coerceAtLeast(1)
        val eased = t * t
        (UNFOLLOW_MIN_AMPLITUDE + (UNFOLLOW_MAX_RAMP_AMPLITUDE - UNFOLLOW_MIN_AMPLITUDE) * eased)
            .toInt()
            .coerceIn(1, 255)
    }
    return VibrationEffect.createWaveform(timings, amplitudes, -1)
}

private fun Vibrator.vibrateTouch(effect: VibrationEffect) {
    try {
        vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
    } catch (_: Exception) {
    }
}

private fun Vibrator.cancelSafely() {
    try {
        cancel()
    } catch (_: Exception) {
    }
}

@Composable
fun ChannelAvatarCard(
    channel: Channel,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onUnfollow: (() -> Unit)? = null,
) {
    val avatarModel: Any? = remember(channel.avatarBase64, channel.avatarUrl) {
        if (channel.avatarBase64.isNotBlank()) {
            try {
                android.util.Base64.decode(channel.avatarBase64, android.util.Base64.DEFAULT)
            } catch (_: Exception) {
                channel.avatarUrl.ifEmpty { null }
            }
        } else {
            channel.avatarUrl.ifEmpty { null }
        }
    }

    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnUnfollow by rememberUpdatedState(onUnfollow)
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val viewConfiguration = LocalViewConfiguration.current
    val vibrator = remember(context) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    }
    val hasVibrator = remember(vibrator) { vibrator?.hasVibrator() == true }
    val supportsDynamicVibration = remember(vibrator) {
        vibrator?.hasVibrator() == true && vibrator.hasAmplitudeControl()
    }
    val rampEffect = remember(supportsDynamicVibration) {
        if (supportsDynamicVibration) buildRampVibrationEffect() else null
    }

    val fillProgress = remember(channel.id) { Animatable(0f) }
    val popScale = remember(channel.id) { Animatable(1f) }
    val popAlpha = remember(channel.id) { Animatable(1f) }
    var isUnfollowing by remember(channel.id) { mutableStateOf(false) }

    DisposableEffect(channel.id, vibrator) {
        onDispose {
            if (!isUnfollowing) {
                vibrator?.cancelSafely()
            }
        }
    }

    val progress = fillProgress.value
    val baseBorderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    }
    val borderColor = if (progress > 0f) {
        lerp(baseBorderColor, ChannelDangerRed, (progress * 1.5f).coerceIn(0f, 1f))
    } else {
        baseBorderColor
    }
    val borderWidth = if (isSelected || progress > 0f) 2.5.dp else 1.dp

    val gestureModifier = if (onUnfollow != null) {
        Modifier
            .semantics {
                role = Role.Button
                onClick {
                    currentOnClick()
                    true
                }
            }
            .pointerInput(channel.id) {
                awaitEachGesture {
                    // Only begins on a fresh ACTION_DOWN, so holding through removal never chains to a sibling.
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (isUnfollowing) return@awaitEachGesture

                    val touchSlop = viewConfiguration.touchSlop
                    val holdJob = coroutineScope.launch {
                        delay(UNFOLLOW_HOLD_GRACE_MS.milliseconds)
                        if (supportsDynamicVibration && rampEffect != null) {
                            vibrator?.vibrateTouch(rampEffect)
                        }
                        fillProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(
                                durationMillis = UNFOLLOW_HOLD_FILL_MS,
                                easing = LinearEasing,
                            ),
                        )
                        val unfollowCallback = currentOnUnfollow
                        if (isActive && !isUnfollowing && unfollowCallback != null) {
                            isUnfollowing = true
                            when {
                                supportsDynamicVibration -> vibrator?.vibrateTouch(
                                    VibrationEffect.createOneShot(UNFOLLOW_CONFIRM_VIBRATION_MS, 255),
                                )
                                hasVibrator -> vibrator?.vibrateTouch(
                                    VibrationEffect.createOneShot(
                                        UNFOLLOW_FALLBACK_VIBRATION_MS,
                                        VibrationEffect.DEFAULT_AMPLITUDE,
                                    ),
                                )
                                else -> hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            // Run pop outside holdJob so lifting the finger mid-pop still finishes unfollowing.
                            coroutineScope.launch {
                                popScale.snapTo(0.95f)
                                popScale.animateTo(
                                    targetValue = 1.08f,
                                    animationSpec = tween(75, easing = FastOutSlowInEasing),
                                )
                                coroutineScope {
                                    launch {
                                        popScale.animateTo(
                                            targetValue = 0f,
                                            animationSpec = tween(150, easing = FastOutLinearInEasing),
                                        )
                                    }
                                    launch {
                                        popAlpha.animateTo(
                                            targetValue = 0f,
                                            animationSpec = tween(150, easing = LinearEasing),
                                        )
                                    }
                                }
                                unfollowCallback()
                            }
                        }
                    }

                    var released = false
                    while (!isUnfollowing) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || change.isConsumed || event.changes.count { it.pressed } > 1) {
                            break
                        }
                        if ((change.position - down.position).getDistance() > touchSlop) {
                            break
                        }
                        if (!change.pressed) {
                            released = true
                            break
                        }
                    }

                    if (!isUnfollowing) {
                        holdJob.cancel()
                        if (supportsDynamicVibration) {
                            vibrator?.cancelSafely()
                        }
                        val hadStartedFilling = fillProgress.value > 0f
                        if (hadStartedFilling) {
                            coroutineScope.launch {
                                fillProgress.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                                )
                            }
                        }
                        if (released && !hadStartedFilling) {
                            currentOnClick()
                        }
                    }
                }
            }
    } else {
        Modifier.clickable(onClick = onClick)
    }

    Column(
        modifier = modifier
            .width(76.dp)
            .graphicsLayer {
                val holdTensionScale = if (isUnfollowing) 1f else 1f - (0.05f * progress)
                scaleX = popScale.value * holdTensionScale
                scaleY = popScale.value * holdTensionScale
                alpha = popAlpha.value
            }
            .then(gestureModifier)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(58.dp)
                .border(borderWidth, borderColor, CircleShape)
                .padding(3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (avatarModel != null) {
                    AsyncImage(
                        model = avatarModel,
                        contentDescription = channel.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.AccountCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                }

                if (progress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .drawBehind {
                                val p = progress.coerceIn(0f, 1f)
                                drawRect(color = ChannelDangerRed.copy(alpha = 0.18f * p))
                                val fillHeight = size.height * p
                                drawRect(
                                    color = ChannelDangerRed.copy(alpha = 0.52f),
                                    topLeft = Offset(0f, size.height - fillHeight),
                                    size = Size(size.width, fillHeight),
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = (progress * 1.6f).coerceIn(0f, 0.95f)),
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer {
                                    val iconScale = 0.72f + (0.30f * progress.coerceIn(0f, 1f))
                                    scaleX = iconScale
                                    scaleY = iconScale
                                },
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = channel.title,
            fontSize = 12.sp,
            lineHeight = 15.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = if (progress > 0f) {
                lerp(
                    if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    ChannelDangerRed,
                    progress.coerceIn(0f, 1f),
                )
            } else if (isSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun AllChannelsCard(
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .width(76.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(58.dp)
                .then(
                    if (isSelected) {
                        Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, CircleShape)
                    } else {
                        Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), CircleShape)
                    }
                )
                .padding(3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHighest
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Subscriptions,
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = stringResource(R.string.channels_filter_all),
            fontSize = 12.sp,
            lineHeight = 15.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
