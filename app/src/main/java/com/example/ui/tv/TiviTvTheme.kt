package com.example.ui.tv

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Shapes
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import com.example.R

/**
 * Apple Liquid Glass (iOS / macOS / tvOS latest HIG) design tokens for Jetpack Compose for TV.
 * Optical neutrality first: layered translucent obsidian-graphite glass with directional
 * specular rims, top-edge caustic sheen, subtle bottom bounce light, and concentric corner radii.
 * Vibrant Apple System pigments are reserved strictly for live status, focus, and semantic cues.
 */
object TiviColors {
    val BgDark = Color(0xFF05070B)

    // Layered optical translucent glass surfaces (cool neutral obsidian, never muddy navy)
    val GlassSheetTop = Color(0xD41B212D)
    val GlassSheetMid = Color(0xC4131822)
    val GlassSheetBottom = Color(0xC20C1018)

    val GlassChromeTop = Color(0xBA1A202C)
    val GlassChromeBottom = Color(0xA60E121B)

    val GlassFloatingTop = Color(0xC9202736)
    val GlassFloatingBottom = Color(0xB3121722)

    val GlassModule = Color(0x16FFFFFF)
    val GlassModuleElevated = Color(0x21FFFFFF)
    val GlassCard = Color(0x13FFFFFF)
    val GlassCardHover = Color(0x21FFFFFF)
    val GlassCardPressed = Color(0x30FFFFFF)
    val GlassCardElevated = Color(0x24FFFFFF)
    val GlassRecessed = Color(0x4D000000)
    val GlassTrack = Color(0x33FFFFFF)
    val GlassScrim = Color(0x80020408)
    val GlassScrimStrong = Color(0xB5020408)

    // Hairline specular rims & inner separators
    val GlassStroke = Color(0x29FFFFFF)
    val GlassStrokeStrong = Color(0x4AFFFFFF)
    val GlassStrokeFocused = Color(0xF5FFFFFF)
    val GlassDivider = Color(0x1EFFFFFF)
    val GlassDividerStrong = Color(0x2EFFFFFF)

    // Luminous frosted focus pill (Apple tvOS HIG focus highlight)
    val FocusSurface = Color(0xF5FFFFFF)
    val TextOnFocus = Color(0xFF0A0D14)

    // Apple System semantic pigments (dark-appearance calibrated)
    val AccentBlue = Color(0xFF0A84FF)
    val AccentBlueSoft = Color(0xFF64D2FF)
    val AccentIndigo = Color(0xFF5E5CE6)
    val AccentAmber = Color(0xFFFFD60A)
    val AccentOrange = Color(0xFFFF9F0A)
    val AccentEmerald = Color(0xFF30D158)
    val AccentRose = Color(0xFFFF453A)

    // Optical label hierarchy (Apple dark vibrant labels)
    val TextPrimary = Color(0xFFF7F9FC)
    val TextSecondary = Color(0xC7EBF0F7)
    val TextMuted = Color(0x8CE0E7F2)
    val TextQuaternary = Color(0x5CE0E7F2)

    // Multi-stop directional specular rims (top-left light source + subtle bottom bounce)
    val RimBrush: Brush = Brush.linearGradient(
        colors = listOf(
            Color(0x70FFFFFF),
            Color(0x29FFFFFF),
            Color(0x14FFFFFF),
            Color(0x38DCEBFF)
        )
    )

    val ChromeRimBrush: Brush = Brush.linearGradient(
        colors = listOf(
            Color(0x66FFFFFF),
            Color(0x26FFFFFF),
            Color(0x12FFFFFF),
            Color(0x30CFE6FF)
        )
    )

    val SubtleRimBrush: Brush = Brush.linearGradient(
        colors = listOf(
            Color(0x45FFFFFF),
            Color(0x16FFFFFF),
            Color(0x0DFFFFFF),
            Color(0x24DCEBFF)
        )
    )

    val SheetBackgroundBrush: Brush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to GlassSheetTop,
            0.48f to GlassSheetMid,
            1.0f to GlassSheetBottom
        )
    )

    val ChromeBackgroundBrush: Brush = Brush.verticalGradient(
        colors = listOf(GlassChromeTop, GlassChromeBottom)
    )

    val FloatingBackgroundBrush: Brush = Brush.verticalGradient(
        colors = listOf(GlassFloatingTop, GlassFloatingBottom)
    )

    val ProgressFillBrush: Brush = Brush.horizontalGradient(
        colors = listOf(AccentBlueSoft, Color.White)
    )
}

/**
 * Concentric corner geometry tokens aligned with Apple Liquid Glass HIG.
 * Outer sheet > module > card/tile > compact badge/pill.
 */
object TiviRadii {
    val Sheet = 30.dp
    val Panel = 26.dp
    val Module = 22.dp
    val Card = 16.dp
    val Control = 14.dp
    val Badge = 10.dp
    val Input = 16.dp
}

/**
 * Fluid spring motion presets inspired by Apple's spatial/interactive physics.
 */
object TiviMotion {
    val InteractiveScale = spring<Float>(
        dampingRatio = 0.78f,
        stiffness = Spring.StiffnessMedium
    )
    val SpatialPop = spring<Float>(
        dampingRatio = 0.86f,
        stiffness = Spring.StiffnessMediumLow
    )
}

enum class GlassTier {
    Sheet,
    Chrome,
    Floating,
    Module,
    Card
}

/**
 * Optical Liquid Glass container featuring layered translucent tint,
 * top-edge caustic reflection sheen, subtle bottom bounce glow, and directional hairline rim.
 * Designed for crisp 60fps rendering over hardware Video SurfaceView + TV GPUs.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    tier: GlassTier = GlassTier.Chrome,
    borderWidth: Dp = 0.65.dp,
    accentRim: Color? = null
): Modifier {
    val bgModifier = when (tier) {
        GlassTier.Sheet -> background(TiviColors.SheetBackgroundBrush, shape)
        GlassTier.Chrome -> background(TiviColors.ChromeBackgroundBrush, shape)
        GlassTier.Floating -> background(TiviColors.FloatingBackgroundBrush, shape)
        GlassTier.Module -> background(TiviColors.GlassModule, shape)
        GlassTier.Card -> background(TiviColors.GlassCard, shape)
    }
    val rimBrush = when (tier) {
        GlassTier.Sheet -> TiviColors.RimBrush
        GlassTier.Chrome, GlassTier.Floating -> TiviColors.ChromeRimBrush
        GlassTier.Module, GlassTier.Card -> TiviColors.SubtleRimBrush
    }
    val borderModifier = if (accentRim != null) {
        border(borderWidth, accentRim, shape)
    } else {
        border(width = borderWidth, brush = rimBrush, shape = shape)
    }
    val topSheenAlpha = when (tier) {
        GlassTier.Sheet -> 0.11f
        GlassTier.Chrome -> 0.13f
        GlassTier.Floating -> 0.15f
        GlassTier.Module -> 0.06f
        GlassTier.Card -> 0.05f
    }
    val bottomBounceAlpha = when (tier) {
        GlassTier.Sheet -> 0.045f
        GlassTier.Chrome, GlassTier.Floating -> 0.06f
        GlassTier.Module, GlassTier.Card -> 0.025f
    }
    return this
        .clip(shape)
        .then(bgModifier)
        .drawWithContent {
            // Directional caustic highlight near top glass bevel
            drawRect(
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to Color.White.copy(alpha = topSheenAlpha),
                        0.26f to Color.White.copy(alpha = topSheenAlpha * 0.28f),
                        0.52f to Color.Transparent
                    )
                ),
                topLeft = Offset.Zero,
                size = Size(size.width, size.height * 0.52f)
            )
            // Soft cool optical bounce near bottom edge
            drawRect(
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Transparent,
                        0.68f to Color.Transparent,
                        1.0f to Color(0xFFD6E9FF).copy(alpha = bottomBounceAlpha)
                    )
                ),
                topLeft = Offset.Zero,
                size = size
            )
            drawContent()
        }
        .then(borderModifier)
}

val TiviInterFamily = FontFamily(
    Font(R.font.inter, FontWeight.Normal),
    Font(R.font.inter, FontWeight.Medium),
    Font(R.font.inter, FontWeight.SemiBold),
    Font(R.font.inter, FontWeight.Bold)
)

const val TABULAR_NUMS = "tnum"

/**
 * Semantic Apple HIG-inspired typographic helpers keeping tracking, optical weights,
 * and tabular numeric alignment consistent across every screen.
 */
object TiviType {
    val SheetTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.4).sp,
        color = TiviColors.TextPrimary
    )
    val ModalTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        lineHeight = 23.sp,
        letterSpacing = (-0.35).sp,
        color = TiviColors.TextPrimary
    )
    val SectionHeader = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp,
        color = TiviColors.TextMuted
    )
    val CardTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        letterSpacing = (-0.15).sp,
        color = TiviColors.TextPrimary
    )
    val Body = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = TiviColors.TextSecondary
    )
    val Caption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        color = TiviColors.TextMuted
    )
    val NumericBadge = TextStyle(
        fontFamily = TiviInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = TABULAR_NUMS,
        color = TiviColors.TextPrimary
    )
    val NumericHero = TextStyle(
        fontFamily = TiviInterFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 42.sp,
        lineHeight = 46.sp,
        letterSpacing = 1.2.sp,
        fontFeatureSettings = TABULAR_NUMS,
        color = TiviColors.TextPrimary
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
private val TiviDarkColorScheme = darkColorScheme(
    primary = TiviColors.AccentBlue,
    onPrimary = Color.White,
    primaryContainer = TiviColors.AccentBlue.copy(alpha = 0.24f),
    onPrimaryContainer = TiviColors.AccentBlueSoft,
    secondary = TiviColors.AccentBlueSoft,
    onSecondary = TiviColors.TextOnFocus,
    background = TiviColors.BgDark,
    onBackground = TiviColors.TextPrimary,
    surface = TiviColors.GlassSheetTop,
    onSurface = TiviColors.TextPrimary,
    surfaceVariant = TiviColors.GlassCardElevated,
    onSurfaceVariant = TiviColors.TextSecondary,
    error = TiviColors.AccentRose,
    onError = Color.White,
    border = TiviColors.GlassStroke
)

@OptIn(ExperimentalTvMaterial3Api::class)
private val TiviTvTypography = Typography(
    titleLarge = TiviType.SheetTitle,
    titleMedium = TiviType.ModalTitle,
    titleSmall = TiviType.CardTitle,
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        color = TiviColors.TextPrimary
    ),
    bodyMedium = TiviType.Body,
    bodySmall = TiviType.Caption,
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        color = TiviColors.TextPrimary
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        color = TiviColors.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 10.5.sp,
        color = TiviColors.TextMuted
    )
)

@OptIn(ExperimentalTvMaterial3Api::class)
private val TiviTvShapes = Shapes(
    small = RoundedCornerShape(TiviRadii.Control),
    medium = RoundedCornerShape(TiviRadii.Card),
    large = RoundedCornerShape(TiviRadii.Module),
    extraLarge = RoundedCornerShape(TiviRadii.Sheet)
)

private object NoOpIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = NoOpIndicationNode()
    override fun hashCode(): Int = System.identityHashCode(this)
    override fun equals(other: Any?): Boolean = other === this
}

private class NoOpIndicationNode : Modifier.Node(), DrawModifierNode {
    override fun ContentDrawScope.draw() {
        drawContent()
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TiviDarkColorScheme,
        typography = TiviTvTypography,
        shapes = TiviTvShapes
    ) {
        CompositionLocalProvider(LocalIndication provides NoOpIndication) {
            content()
        }
    }
}
