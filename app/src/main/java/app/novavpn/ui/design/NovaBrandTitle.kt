package app.novavpn.ui.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.example.R

@Composable
fun NovaBrandTitle(
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.headlineLarge,
    color: Color = NovaPalette.current.textPrimary,
    fontSize: TextUnit = style.fontSize,
    fontWeight: FontWeight? = style.fontWeight,
    text: String = stringResource(R.string.home_brand_title)
) {
    val density = LocalDensity.current
    val resolvedFontSize = when {
        fontSize.isSpecified -> fontSize
        style.fontSize.isSpecified -> style.fontSize
        else -> 22.sp
    }
    val iconSize = with(density) { (resolvedFontSize * 1.05f).toDp() }
    val resolvedStyle = style.copy(
        fontSize = resolvedFontSize,
        fontWeight = fontWeight ?: style.fontWeight
    )

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = text,
                style = resolvedStyle,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(6.dp))
            Image(
                painter = painterResource(R.drawable.ic_brand_fire_heart),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

@Composable
fun NovaWelcomeBrandTitle(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Center
) {
    val resolvedFontSize = if (style.fontSize.isSpecified) style.fontSize else 24.sp
    val iconExtent = resolvedFontSize * 1.08f
    val inlineId = "nova_fire_heart"
    val annotated = buildAnnotatedString {
        val idx = text.indexOf("Nova")
        if (idx >= 0) {
            val end = idx + 4
            append(text.substring(0, end))
            append(" ")
            appendInlineContent(inlineId, "\u2764")
            append(text.substring(end))
        } else {
            append(text)
            append(" ")
            appendInlineContent(inlineId, "\u2764")
        }
    }
    val inlineContent = mapOf(
        inlineId to InlineTextContent(
            placeholder = Placeholder(
                width = iconExtent,
                height = iconExtent,
                placeholderVerticalAlign = PlaceholderVerticalAlign.Center
            )
        ) {
            Image(
                painter = painterResource(R.drawable.ic_brand_fire_heart),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
    )
    Text(
        text = annotated,
        inlineContent = inlineContent,
        style = style,
        color = color,
        textAlign = textAlign,
        modifier = modifier
    )
}
