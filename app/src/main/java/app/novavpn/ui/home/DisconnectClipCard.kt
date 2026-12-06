package app.novavpn.ui.home

import android.media.MediaPlayer
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.novavpn.ui.glass.LocalGlassLook
import com.example.R
import kotlinx.coroutines.delay

@Composable
fun DisconnectClipOverlay(
    visible: Boolean,
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit
) {
    if (!visible) return
    val look = LocalGlassLook.current
    val context = LocalContext.current

    var isVisible by remember(visible) { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (visible) {
            isVisible = true
            delay(3_500L)
            isVisible = false
            delay(400L) // wait for fade out animation
            onDismiss()
        }
    }

    Popup(
        alignment = Alignment.BottomCenter,
        properties = PopupProperties(
            focusable = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            clippingEnabled = false
        )
    ) {
        Box(
            modifier = modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 90.dp, start = 24.dp, end = 24.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            AnimatedVisibility(
                visible = isVisible,
                enter = fadeIn(spring(stiffness = Spring.StiffnessMedium)) + scaleIn(
                    initialScale = 0.85f,
                    animationSpec = spring(dampingRatio = 0.7f)
                ),
                exit = fadeOut(spring(stiffness = Spring.StiffnessMedium)) + scaleOut(targetScale = 0.9f)
            ) {
                val cardShape = RoundedCornerShape(20.dp)
                val videoShape = RoundedCornerShape(16.dp)
                Box(
                    modifier = Modifier
                        .shadow(16.dp, cardShape)
                        .clip(cardShape)
                        .background(look.solidSurface)
                        .border(1.dp, look.cardBorder, cardShape)
                        .padding(10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(130.dp)
                                .clip(videoShape)
                                .background(Color.Black)
                        ) {
                            AndroidView(
                                factory = { ctx ->
                                    TextureView(ctx).apply {
                                        alpha = 0.9f
                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                            private var mediaPlayer: MediaPlayer? = null

                                            override fun onSurfaceTextureAvailable(
                                                surface: android.graphics.SurfaceTexture,
                                                width: Int,
                                                height: Int
                                            ) {
                                                runCatching {
                                                    val mp = MediaPlayer.create(ctx, R.raw.disconnect_clip).apply {
                                                        setSurface(android.view.Surface(surface))
                                                        isLooping = true
                                                        setVolume(0f, 0f)
                                                        start()
                                                    }
                                                    mediaPlayer = mp
                                                }
                                            }

                                            override fun onSurfaceTextureSizeChanged(
                                                surface: android.graphics.SurfaceTexture,
                                                width: Int,
                                                height: Int
                                            ) {}

                                            override fun onSurfaceTextureDestroyed(
                                                surface: android.graphics.SurfaceTexture
                                            ): Boolean {
                                                runCatching {
                                                    mediaPlayer?.stop()
                                                    mediaPlayer?.release()
                                                }
                                                mediaPlayer = null
                                                return true
                                            }

                                            override fun onSurfaceTextureUpdated(
                                                surface: android.graphics.SurfaceTexture
                                            ) {}
                                        }
                                    }
                                },
                                modifier = Modifier
                                    .size(130.dp)
                                    .clip(videoShape)
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = context.getString(R.string.msg_disconnect_exit_taunt),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = look.textPrimary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(180.dp)
                        )
                    }
                }
            }
        }
    }
}
