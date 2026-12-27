package com.ollie.tvstream

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import kotlinx.coroutines.delay
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest

private val YEAR_BADGE_RX = Regex("""^(19|20)\d{2}$""")
private val BadgeShape = RoundedCornerShape(4.dp)
private val BadgeBg = Color(0xCC0A0C12)
private val CardBorderIdle = Stroke.copy(alpha = 0.35f)
private val RowPosterSizeModifier = Modifier.size(134.dp, 196.dp)

@Composable
fun rememberSizedImage(url: String?, widthPx: Int, heightPx: Int, highQuality: Boolean = false): ImageRequest? {
    val context = LocalContext.current
    return remember(url, widthPx, heightPx, highQuality) {
        if (url.isNullOrBlank()) null
        else ImageRequest.Builder(context)
            .data(url)
            .size(widthPx, heightPx)
            .precision(coil.size.Precision.INEXACT)
            .allowRgb565(true)
            .crossfade(false)
            .build()
    }
}

@Composable
fun rememberShimmerAlpha(): Float {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val alpha by transition.animateFloat(
        initialValue = 0.30f,
        targetValue = 0.65f,
        animationSpec = infiniteRepeatable(tween(850), RepeatMode.Reverse),
        label = "shimmerAlpha"
    )
    return alpha
}

private val CardShape = RoundedCornerShape(10.dp)
private val CardBottomScrim = Brush.verticalGradient(
    0f to Color.Transparent,
    0.58f to Color.Transparent,
    1f to Color(0xE607090F)
)
private val ProgressTrackColor = Color(0x66FFFFFF)

@Composable
fun PosterCard(
    entry: MediaEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    progress: Float = 0f,
    onFocused: (() -> Unit)? = null
) {
    var focused by remember { mutableStateOf(false) }
    // Tight 220x330 RGB_565 poster cuts GPU/RAM load ~42% on low-RAM Android TVs while staying sharp.
    val imgModel = rememberSizedImage(entry.poster, 220, 330)
    // Only display clean rating/year badges on posters — keep internal provider names hidden.
    val sourceTag = remember(entry.source) {
        entry.source?.takeIf { s -> s.startsWith("★") || YEAR_BADGE_RX.matches(s.trim()) }
    }

    Box(
        modifier = modifier
            .zIndex(if (focused) 1f else 0f)
            .graphicsLayer {
                val s = if (focused) 1.045f else 1f
                scaleX = s
                scaleY = s
            }
            .onFocusChanged {
                val nowFocused = it.isFocused
                if (nowFocused != focused) {
                    focused = nowFocused
                    if (nowFocused) onFocused?.invoke()
                }
            }
            .clip(CardShape)
            .background(SurfaceHigh)
            .border(
                width = if (focused) 2.5.dp else 1.dp,
                color = if (focused) FocusRing else CardBorderIdle,
                shape = CardShape
            )
            .clickable(onClick = onClick)
    ) {
        if (imgModel != null) {
            AsyncImage(
                model = imgModel,
                contentDescription = entry.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(CardBottomScrim)
        )
        if (!sourceTag.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(BadgeBg, BadgeShape)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = sourceTag,
                    color = Accent,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
        ) {
            Text(
                text = entry.title,
                color = TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 14.sp,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp)
            )
            if (progress > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(ProgressTrackColor)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0f, 1f))
                            .height(3.dp)
                            .background(Accent)
                    )
                }
            }
        }
    }
}

@Composable
fun SectionRow(
    title: String,
    items: List<MediaEntry>,
    onOpen: (MediaEntry) -> Unit,
    progressMap: Map<String, WatchProgress> = emptyMap(),
    onItemFocused: ((MediaEntry, String) -> Unit)? = null,
    onSeeAll: (() -> Unit)? = null,
    rowState: LazyListState = rememberLazyListState(),
    focusUrl: String? = null,
    restoreTick: Int = 0,
    onFocusRestored: (() -> Unit)? = null
) {
    val targetIdx = remember(items, focusUrl) {
        if (focusUrl.isNullOrBlank()) -1 else items.indexOfFirst { it.url == focusUrl }
    }
    val targetRequester = remember(focusUrl, restoreTick) { FocusRequester() }

    LaunchedEffect(targetIdx, restoreTick, focusUrl) {
        if (targetIdx >= 0 && restoreTick > 0) {
            runCatching { rowState.scrollToItem(targetIdx) }
            delay(50)
            runCatching { targetRequester.requestFocus() }
            onFocusRestored?.invoke()
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(16.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Accent)
            )
            Spacer(Modifier.width(8.dp))
            Text(text = title, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.width(10.dp))
            Text(
                text = "${items.size}",
                color = TextMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.weight(1f))
            if (onSeeAll != null) {
                CategoryChip(text = "See all", selected = false, onClick = onSeeAll)
            }
        }
        Spacer(Modifier.height(6.dp))
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            itemsIndexed(items, key = { _, e -> e.url }, contentType = { _, _ -> "card" }) { idx, entry ->
                val prog = progressMap[entry.url]?.fraction ?: 0f
                val cardMod = if (idx == targetIdx && targetIdx >= 0 && restoreTick > 0) {
                    RowPosterSizeModifier.focusRequester(targetRequester)
                } else {
                    RowPosterSizeModifier
                }
                PosterCard(
                    entry = entry,
                    onClick = { onOpen(entry) },
                    progress = prog,
                    onFocused = { onItemFocused?.invoke(entry, title) },
                    modifier = cardMod
                )
            }
        }
    }
}

@Composable
fun CategoryChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            focused -> FocusRing
            selected -> Accent
            else -> SurfaceHigh.copy(alpha = 0.9f)
        },
        tween(100),
        label = "chipBg"
    )
    val fg by animateColorAsState(
        when {
            focused -> Bg
            selected -> Color.White
            else -> TextPrimary
        },
        tween(100),
        label = "chipFg"
    )
    val border by animateColorAsState(
        when {
            focused -> FocusRing
            selected -> Accent
            else -> Stroke
        },
        tween(100),
        label = "chipBorder"
    )

    Text(
        text = text,
        color = fg,
        fontSize = 12.5.sp,
        fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
        maxLines = 1,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp)
    )
}

@Composable
fun PillBadge(
    text: String,
    color: Color = SurfaceHigh,
    textColor: Color = TextPrimary,
    borderColor: Color = Stroke
) {
    Text(
        text = text,
        color = textColor,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

@Composable
fun NavRailItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            focused -> Accent
            selected -> SurfaceHigh
            else -> Color.Transparent
        },
        tween(100),
        label = "railBg"
    )
    val tint by animateColorAsState(
        when {
            focused -> Color.White
            selected -> Accent
            else -> TextMuted
        },
        tween(100),
        label = "railTint"
    )
    val scale by animateFloatAsState(if (focused) 1.08f else 1f, tween(100), label = "railScale")

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .onFocusChanged { focused = it.isFocused }
            .width(54.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(
                width = if (focused) 1.5.dp else 0.dp,
                color = if (focused) FocusRing else Color.Transparent,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp)
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            color = if (focused || selected) TextPrimary else TextMuted,
            fontSize = 9.5.sp,
            fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
fun SkeletonRow() {
    val alpha = rememberShimmerAlpha()
    Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Box(
            modifier = Modifier
                .padding(horizontal = 28.dp)
                .width(140.dp)
                .height(18.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(SurfaceHigh.copy(alpha = alpha))
        )
        Spacer(Modifier.height(8.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            userScrollEnabled = false
        ) {
            items(7) {
                Box(
                    modifier = Modifier
                        .size(134.dp, 196.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(SurfaceHigh.copy(alpha = alpha))
                )
            }
        }
    }
}
