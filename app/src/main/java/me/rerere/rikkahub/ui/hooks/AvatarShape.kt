package me.rerere.rikkahub.ui.hooks

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Shape
import kotlin.math.roundToInt

@Composable
fun rememberAvatarShape(
    loading: Boolean,
    restingShape: Shape = CircleShape,
): Shape {
    if (!loading) return restingShape
    val infiniteTransition = rememberInfiniteTransition(label = "avatar_shape")
    val rotateAngle =
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec =
                infiniteRepeatable(
                    animation =
                        tween(
                            durationMillis = 3000,
                            easing = LinearEasing,
                        ),
                ),
            label = "avatar_rotate",
        )
    return MaterialShapes.Cookie6Sided.toShape(rotateAngle.value.roundToInt())
}
