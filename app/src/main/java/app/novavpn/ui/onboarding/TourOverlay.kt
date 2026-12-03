package app.novavpn.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlinx.coroutines.delay

private data class TourStepSpec(
    val icon: ImageVector,
    val titleRes: Int,
    val bodyRes: Int
)

@Composable
fun TourOverlay(
    onDismiss: () -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val steps = remember {
        listOf(
            TourStepSpec(GlassIcons.Power, R.string.tour_power_title, R.string.tour_power_body),
            TourStepSpec(GlassIcons.Pause, R.string.tour_pause_title, R.string.tour_pause_body),
            TourStepSpec(GlassIcons.Routing, R.string.tour_route_title, R.string.tour_route_body),
            TourStepSpec(GlassIcons.Globe, R.string.tour_profiles_title, R.string.tour_profiles_body),
            TourStepSpec(GlassIcons.Gauge, R.string.tour_stats_title, R.string.tour_stats_body),
            TourStepSpec(GlassIcons.Layers, R.string.tour_settings_title, R.string.tour_settings_body)
        )
    }

    var stepIndex by remember { mutableIntStateOf(0) }
    val primaryFocus = remember { FocusRequester() }
    val scrimInteraction = remember { MutableInteractionSource() }

    BackHandler {
        if (stepIndex > 0) {
            stepIndex--
        } else {
            onDismiss()
        }
    }

    LaunchedEffect(isTv, stepIndex) {
        if (isTv) {
            delay(60)
            runCatching { primaryFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.68f))
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = {}
            )
            .safeDrawingPadding()
            .padding(horizontal = 20.dp, vertical = 24.dp)
            .testTag("tour_overlay"),
        contentAlignment = Alignment.Center
    ) {
        GlassCard(
            modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
            elevated = true
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassBadge(
                        text = fmtDigits(
                            stringResource(R.string.tour_step_counter, stepIndex + 1, steps.size)
                        ),
                        color = look.accent
                    )
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("tour_skip_button")
                    ) {
                        Text(
                            text = stringResource(R.string.tour_skip),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                    }
                }

                AnimatedContent(
                    targetState = stepIndex,
                    transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(160)) },
                    label = "tour_step_anim"
                ) { activeIdx ->
                    val currentStep = steps[activeIdx]
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(
                                    Brush.linearGradient(
                                        listOf(
                                            look.accent.copy(alpha = 0.28f),
                                            look.secondaryAccent.copy(alpha = 0.22f)
                                        )
                                    )
                                )
                                .border(1.dp, look.accent.copy(alpha = 0.48f), RoundedCornerShape(20.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = currentStep.icon,
                                contentDescription = stringResource(currentStep.titleRes),
                                tint = look.accent,
                                modifier = Modifier.size(32.dp)
                            )
                        }

                        Text(
                            text = stringResource(currentStep.titleRes),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary,
                            textAlign = TextAlign.Center
                        )

                        Text(
                            text = stringResource(currentStep.bodyRes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textSecondary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    steps.indices.forEach { idx ->
                        val active = idx == stepIndex
                        val dotWidth by animateDpAsState(
                            targetValue = if (active) 22.dp else 8.dp,
                            animationSpec = spring(),
                            label = "tour_dot_$idx"
                        )
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .height(8.dp)
                                .width(dotWidth)
                                .clip(CircleShape)
                                .background(
                                    if (active) look.accent else look.textMuted.copy(alpha = 0.35f)
                                )
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (stepIndex > 0) Arrangement.SpaceBetween else Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (stepIndex > 0) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.tour_back),
                            icon = GlassIcons.ChevronLeft,
                            onClick = { if (stepIndex > 0) stepIndex-- },
                            modifier = Modifier.testTag("tour_back_button")
                        )
                    }
                    val isLast = stepIndex == steps.lastIndex
                    GlassCapsuleButton(
                        text = stringResource(if (isLast) R.string.tour_done else R.string.tour_next),
                        icon = if (isLast) GlassIcons.Check else GlassIcons.ChevronRight,
                        prominent = true,
                        focusRequester = primaryFocus,
                        onClick = {
                            if (isLast) {
                                onDismiss()
                            } else {
                                stepIndex++
                            }
                        },
                        modifier = Modifier.testTag("tour_next_button")
                    )
                }
            }
        }
    }
}
