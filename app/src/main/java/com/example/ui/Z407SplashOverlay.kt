package com.example.ui

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import kotlinx.coroutines.delay

/**
 * Full-resolution lightweight animated WebP splash overlay (640x360, ~350 KB).
 * Never displays the static app logo and dismisses immediately once [isAppReady] is true.
 */
@Composable
fun Z407SplashOverlay(
    isAppReady: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val splashBg = colorResource(id = R.color.splash_bg)
    val contentDesc = stringResource(id = R.string.speaker_image_description)

    LaunchedEffect(isAppReady) {
        if (isAppReady) {
            onFinished()
        }
    }

    // Safety cap so the splash can never stall indefinitely
    LaunchedEffect(Unit) {
        delay(5000L)
        onFinished()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(splashBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onFinished,
            )
            .testTag("animated_splash_overlay"),
        contentAlignment = Alignment.Center,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val context = LocalContext.current
            val animatedDrawable = remember(context) {
                runCatching {
                    val source = ImageDecoder.createSource(context.resources, R.raw.splash_z407)
                    val drawable = ImageDecoder.decodeDrawable(source)
                    if (drawable is AnimatedImageDrawable) {
                        drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                        drawable
                    } else {
                        null
                    }
                }.getOrNull()
            }

            if (animatedDrawable != null) {
                DisposableEffect(animatedDrawable) {
                    animatedDrawable.start()
                    onDispose {
                        animatedDrawable.stop()
                    }
                }
                AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            contentDescription = contentDesc
                            setImageDrawable(animatedDrawable)
                        }
                    },
                    update = { view ->
                        if (view.drawable !== animatedDrawable) {
                            view.setImageDrawable(animatedDrawable)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 420.dp)
                        .padding(horizontal = 16.dp)
                        .aspectRatio(16f / 9f),
                )
            }
        }
    }
}
