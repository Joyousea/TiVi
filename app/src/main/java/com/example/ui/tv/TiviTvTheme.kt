package com.example.ui.tv

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.res.painterResource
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
 * Apple Liquid Glass (iOS / macOS 27.3.1 & latest HIG) optical design tokens.
 * Neutrally calibrated obsidian-graphite translucency with crisp specular bevel rims,
 * subtle top-left caustic light sheen, cool-to-pearl chromatic bounce, and concentric radii.
 */
object TiviColors {
    val BgDark = Color(0xFF04060A)

    // Layered optical glass densities (cool neutral obsidian-slate)
    val GlassSheetTop = Color(0xDC1C2331)
    val GlassSheetMid = Color(0xCE121824)
    val GlassSheetBottom = Color(0xCC0A0F18)

    val GlassChromeTop = Color(0xCC1E2636)
    val GlassChromeBottom = Color(0xB80E131E)

    val GlassFloatingTop = Color(0xD8222B3C)
    val GlassFloatingBottom = Color(0xC2111724)

    val GlassModule = Color(0x18FFFFFF)
    val GlassModuleElevated = Color(0x24FFFFFF)
    val GlassCard = Color(0x14FFFFFF)
    val GlassCardHover = Color(0x22FFFFFF)
    val GlassCardPressed = Color(0x33FFFFFF)
    val GlassCardElevated = Color(0x28FFFFFF)
    val GlassRecessed = Color(0x52000000)
    val GlassTrack = Color(0x30FFFFFF)
    val GlassScrim = Color(0x78020408)
    val GlassScrimStrong = Color(0xB8020408)

    // Specular rims & optical hairline separators
    val GlassStroke = Color(0x2BFFFFFF)
    val GlassStrokeStrong = Color(0x52FFFFFF)
    val GlassStrokeFocused = Color(0xFAFFFFFF)
    val GlassDivider = Color(0x1FFFFFFF)
    val GlassDividerStrong = Color(0x33FFFFFF)

    // Luminous frosted focus pill (Apple tvOS / visionOS focus state)
    val FocusSurface = Color(0xFAFFFFFF)
    val TextOnFocus = Color(0xFF090C12)

    // Apple System Dark-calibrated semantic accents
    val AccentBlue = Color(0xFF0A84FF)
    val AccentBlueSoft = Color(0xFF64D2FF)
    val AccentIndigo = Color(0xFF5E5CE6)
    val AccentIris = Color(0xFFBF5AF2)
    val AccentAmber = Color(0xFFFFD60A)
    val AccentOrange = Color(0xFFFF9F0A)
    val AccentEmerald = Color(0xFF30D158)
    val AccentRose = Color(0xFFFF453A)

    // Optical vibrant label hierarchy
    val TextPrimary = Color(0xFFF8FAFD)
    val TextSecondary = Color(0xCEEBF1F9)
    val TextMuted = Color(0x94DFE7F4)
    val TextQuaternary = Color(0x61DCE5F2)

    // Multi-stop directional specular refraction rims
    val RimBrush: Brush = Brush.linearGradient(
        colorStops = arrayOf(
            0.0f to Color(0x99FFFFFF),
            0.28f to Color(0x38FFFFFF),
            0.62f to Color(0x14DCEBFF),
            1.0f to Color(0x4CBFE2FF)
        )
    )

    val ChromeRimBrush: Brush = Brush.linearGradient(
        colorStops = arrayOf(
            0.0f to Color(0x8AFFFFFF),
            0.30f to Color(0x30FFFFFF),
            0.65f to Color(0x14FFFFFF),
            1.0f to Color(0x44CBE6FF)
        )
    )

    val SubtleRimBrush: Brush = Brush.linearGradient(
        colorStops = arrayOf(
            0.0f to Color(0x52FFFFFF),
            0.36f to Color(0x1AFFFFFF),
            0.70f to Color(0x0EFFFFFF),
            1.0f to Color(0x2CDCEBFF)
        )
    )

    val SheetBackgroundBrush: Brush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to GlassSheetTop,
            0.44f to GlassSheetMid,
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
        colors = listOf(AccentBlue, AccentBlueSoft, Color.White)
    )

    val SliderFillBrush: Brush = Brush.horizontalGradient(
        colors = listOf(Color(0xE0E6F2FF), Color(0xFCFFFFFF))
    )
}

/**
 * Concentric rounded geometry aligned strictly with Apple Liquid Glass HIG.
 */
object TiviRadii {
    val Sheet = 32.dp
    val Panel = 26.dp
    val Module = 22.dp
    val Card = 17.dp
    val Control = 14.dp
    val Badge = 10.dp
    val Input = 16.dp
}

/**
 * Calibrated spring motion presets echoing iOS / macOS 27 spatial physics.
 */
object TiviMotion {
    val InteractiveScale = spring<Float>(
        dampingRatio = 0.74f,
        stiffness = Spring.StiffnessMedium
    )
    val SpatialPop = spring<Float>(
        dampingRatio = 0.82f,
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
 * Optical Liquid Glass surface with translucent depth tint, top-bevel specular caustic lip,
 * radial top-left ambient sheen, subtle cool bottom bounce glow, and directional hairline rim.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    tier: GlassTier = GlassTier.Chrome,
    borderWidth: Dp = 0.68.dp,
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
        GlassTier.Sheet -> 0.13f
        GlassTier.Chrome -> 0.14f
        GlassTier.Floating -> 0.18f
        GlassTier.Module -> 0.075f
        GlassTier.Card -> 0.055f
    }
    val bottomBounceAlpha = when (tier) {
        GlassTier.Sheet -> 0.055f
        GlassTier.Chrome, GlassTier.Floating -> 0.075f
        GlassTier.Module, GlassTier.Card -> 0.03f
    }
    val innerTopLineAlpha = when (tier) {
        GlassTier.Sheet -> 0.24f
        GlassTier.Floating -> 0.30f
        GlassTier.Chrome -> 0.22f
        GlassTier.Module -> 0.14f
        GlassTier.Card -> 0.10f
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
                        0.22f to Color.White.copy(alpha = topSheenAlpha * 0.34f),
                        0.48f to Color.Transparent
                    )
                ),
                topLeft = Offset.Zero,
                size = Size(size.width, size.height * 0.48f)
            )
            // Subtle top-left corner optical refraction kiss
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFE4F2FF).copy(alpha = topSheenAlpha * 0.55f),
                        Color.Transparent
                    ),
                    center = Offset(size.width * 0.14f, size.height * 0.04f),
                    radius = (size.width.coerceAtLeast(size.height) * 0.62f).coerceAtLeast(48f)
                )
            )
            // Soft cool optical bounce near bottom edge
            drawRect(
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Transparent,
                        0.72f to Color.Transparent,
                        1.0f to Color(0xFFD2E8FF).copy(alpha = bottomBounceAlpha)
                    )
                ),
                topLeft = Offset.Zero,
                size = size
            )
            // Razor-thin inner specular lip across the upper edge
            drawLine(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = innerTopLineAlpha),
                        Color(0xFFCDE9FF).copy(alpha = innerTopLineAlpha * 0.7f),
                        Color.Transparent
                    )
                ),
                start = Offset(size.width * 0.08f, 0.75f),
                end = Offset(size.width * 0.92f, 0.75f),
                strokeWidth = 1.1f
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
 * Reusable TiviAuto Pro Liquid Glass brand emblem for headers and splash states.
 */
@Composable
fun GlassBrandMark(
    sizeDp: Dp = 28.dp,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape((sizeDp * 0.28f))
    Box(
        modifier = modifier
            .size(sizeDp)
            .clip(shape)
            .background(Color(0x18FFFFFF)),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.tiviauto_brand_mark),
            contentDescription = "TiviAuto Pro 图标",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
        )
    }
}

/**
 * Semantic Apple HIG typographic scale with calibrated tracking and tabular numerals.
 */
object TiviType {
    val SheetTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.5.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.45).sp,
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
        letterSpacing = 0.25.sp,
        color = TiviColors.TextMuted
    )
    val CardTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        letterSpacing = (-0.18).sp,
        color = TiviColors.TextPrimary
    )
    val Body = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.5.sp,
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
        fontSize = 44.sp,
        lineHeight = 48.sp,
        letterSpacing = 1.4.sp,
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
