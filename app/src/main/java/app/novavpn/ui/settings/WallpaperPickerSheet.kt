package app.novavpn.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.GlassWallpaper
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.NovaSpacing
import app.novavpn.ui.glass.loadWallpaperThumbnail
import app.novavpn.ui.glass.peekCachedWallpaperThumbnail
import app.novavpn.ui.glass.selectOnAccentColor
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.wallpaperStops
import com.example.R

@Composable
fun wallpaperDisplayName(wp: GlassWallpaper): String = when (wp) {
    GlassWallpaper.BLACK -> stringResource(R.string.wallpaper_black)
    GlassWallpaper.MIDNIGHT -> stringResource(R.string.wallpaper_midnight)
    GlassWallpaper.EMERALD -> stringResource(R.string.wallpaper_emerald)
    GlassWallpaper.VIOLET_NIGHT -> stringResource(R.string.wallpaper_violet_night)
    GlassWallpaper.CRIMSON -> stringResource(R.string.wallpaper_crimson)
    GlassWallpaper.AURORA -> stringResource(R.string.wallpaper_aurora)
    GlassWallpaper.SUNSET -> stringResource(R.string.wallpaper_sunset)
    GlassWallpaper.OCEAN -> stringResource(R.string.wallpaper_ocean)
    GlassWallpaper.MIST -> stringResource(R.string.wallpaper_mist)
    GlassWallpaper.LAGOON -> stringResource(R.string.wallpaper_lagoon)
    GlassWallpaper.DUSK -> stringResource(R.string.wallpaper_dusk)
    GlassWallpaper.GRAPHITE -> stringResource(R.string.wallpaper_graphite)
    GlassWallpaper.PLAIN -> stringResource(R.string.wallpaper_plain)
}

@Composable
fun WallpaperSwatch(
    wallpaper: GlassWallpaper,
    photoId: String,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val stops = remember(wallpaper, look.isDark, look.dynamicColor, colorScheme) {
        wallpaperStops(wallpaper, look.isDark, look.dynamicColor, colorScheme)
    }
    var thumb by remember(photoId) {
        mutableStateOf<ImageBitmap?>(
            if (photoId.isNotBlank()) peekCachedWallpaperThumbnail(photoId) else null
        )
    }
    LaunchedEffect(photoId) {
        if (photoId.isNotBlank() && thumb == null) {
            thumb = loadWallpaperThumbnail(context, photoId)
        }
    }
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(Brush.verticalGradient(colors = stops))
            .border(1.dp, look.rimLo, CircleShape)
    ) {
        val bitmap = thumb
        if (photoId.isNotBlank() && bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
fun WallpaperPickerSheet(
    settings: AppSettings,
    wallpaperIds: List<String>,
    canPickWallpaper: Boolean,
    isImportingWallpaper: Boolean,
    onLaunchGalleryPicker: () -> Unit,
    onRequestDeletePhoto: (String) -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onDismiss: () -> Unit
) {
    val isTv = LocalIsTv.current
    val title = stringResource(R.string.settings_wallpaper)

    val content: @Composable () -> Unit = {
        WallpaperPickerBody(
            settings = settings,
            wallpaperIds = wallpaperIds,
            canPickWallpaper = canPickWallpaper,
            isImportingWallpaper = isImportingWallpaper,
            onLaunchGalleryPicker = onLaunchGalleryPicker,
            onRequestDeletePhoto = onRequestDeletePhoto,
            onUpdateSettings = onUpdateSettings
        )
    }

    if (isTv) {
        GlassModalDialog(
            onDismissRequest = onDismiss,
            title = title,
            icon = GlassIcons.Photo
        ) {
            content()
        }
    } else {
        GlassSheet(
            onDismissRequest = onDismiss,
            title = title,
            icon = GlassIcons.Photo
        ) {
            content()
        }
    }
}

@Composable
private fun WallpaperPickerBody(
    settings: AppSettings,
    wallpaperIds: List<String>,
    canPickWallpaper: Boolean,
    isImportingWallpaper: Boolean,
    onLaunchGalleryPicker: () -> Unit,
    onRequestDeletePhoto: (String) -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val orderedWallpapers = remember {
        buildList {
            add(GlassWallpaper.BLACK)
            GlassWallpaper.entries.forEach { if (it != GlassWallpaper.BLACK) add(it) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(NovaSpacing.m)
    ) {
        // Section 1: Procedural colors & gradients (3-column grid)
        Text(
            text = stringResource(R.string.settings_wallpaper_colors_tab),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = look.textSecondary
        )
        orderedWallpapers.chunked(3).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NovaSpacing.s)
            ) {
                rowItems.forEach { wp ->
                    val label = wallpaperDisplayName(wp)
                    val isSelected = settings.glass.wallpaperImage.isBlank() &&
                        settings.glass.wallpaper == wp
                    val stops = remember(wp, look.isDark, look.dynamicColor, colorScheme) {
                        wallpaperStops(wp, look.isDark, look.dynamicColor, colorScheme)
                    }
                    val tileShape = RoundedCornerShape(14.dp)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(64.dp)
                            .clip(tileShape)
                            .border(
                                width = if (isSelected) 2.5.dp else 1.dp,
                                color = if (isSelected) look.accent else look.rimLo,
                                shape = tileShape
                            )
                            .semantics {
                                contentDescription = label
                                this.selected = isSelected
                            }
                            .tvFocusable(shape = tileShape, scaleOnFocus = 1.03f) {
                                onUpdateSettings {
                                    it.copy(glass = it.glass.copy(wallpaper = wp, wallpaperImage = ""))
                                }
                            }
                            .testTag("settings_wallpaper_gradient_${wp.name.lowercase()}")
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawRect(brush = Brush.verticalGradient(colors = stops))
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.22f))
                                .padding(horizontal = 6.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.align(Alignment.BottomStart)
                            )
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .background(look.accent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = GlassIcons.Check,
                                        contentDescription = null,
                                        tint = selectOnAccentColor(look.accent),
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                repeat(3 - rowItems.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }

        GlassDivider()

        // Section 2: Bundled / imported photos + None
        Text(
            text = stringResource(R.string.settings_wallpaper_photos_tab),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = look.textSecondary
        )
        val photoSlots = remember(wallpaperIds) { listOf("") + wallpaperIds }
        photoSlots.chunked(3).forEach { rowIds ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NovaSpacing.s)
            ) {
                rowIds.forEach { id ->
                    val tileShape = RoundedCornerShape(14.dp)
                    if (id.isEmpty()) {
                        val selected = settings.glass.wallpaperImage.isBlank()
                        val noneDesc = stringResource(R.string.settings_wallpaper_none)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(92.dp)
                                .clip(tileShape)
                                .background(look.pillSurface)
                                .border(
                                    width = if (selected) 2.5.dp else 1.dp,
                                    color = if (selected) look.accent else look.rimLo,
                                    shape = tileShape
                                )
                                .semantics {
                                    contentDescription = noneDesc
                                    this.selected = selected
                                }
                                .tvFocusable(shape = tileShape, scaleOnFocus = 1.03f) {
                                    onUpdateSettings {
                                        it.copy(glass = it.glass.copy(wallpaperImage = ""))
                                    }
                                }
                                .testTag("settings_wallpaper_photo_none"),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 6.dp)
                            ) {
                                Icon(
                                    imageVector = GlassIcons.Layers,
                                    contentDescription = null,
                                    tint = if (selected) look.accent else look.textSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = noneDesc,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) look.textPrimary else look.textSecondary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(6.dp)
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .background(look.accent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = GlassIcons.Check,
                                        contentDescription = null,
                                        tint = selectOnAccentColor(look.accent),
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }
                    } else {
                        val selected = settings.glass.wallpaperImage == id
                        val idx = wallpaperIds.indexOf(id).coerceAtLeast(0)
                        val itemDesc = stringResource(R.string.settings_wallpaper_item_desc, idx + 1)
                        var thumb by remember(id) {
                            mutableStateOf<ImageBitmap?>(peekCachedWallpaperThumbnail(id))
                        }
                        var loading by remember(id) { mutableStateOf(thumb == null) }
                        LaunchedEffect(id) {
                            if (thumb == null) {
                                loading = true
                                thumb = loadWallpaperThumbnail(context, id)
                                loading = false
                            }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(92.dp)
                                .clip(tileShape)
                                .background(look.pillSurface)
                                .border(
                                    width = if (selected) 2.5.dp else 1.dp,
                                    color = if (selected) look.accent else look.rimLo,
                                    shape = tileShape
                                )
                                .semantics {
                                    contentDescription = itemDesc
                                    this.selected = selected
                                }
                                .tvFocusable(shape = tileShape, scaleOnFocus = 1.03f) {
                                    onUpdateSettings {
                                        it.copy(glass = it.glass.copy(wallpaperImage = id))
                                    }
                                }
                                .testTag("settings_wallpaper_photo_$id"),
                            contentAlignment = Alignment.Center
                        ) {
                            val bitmap = thumb
                            if (bitmap != null) {
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else if (loading) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    color = look.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(6.dp)
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .background(look.accent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = GlassIcons.Check,
                                        contentDescription = null,
                                        tint = selectOnAccentColor(look.accent),
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                                val deleteDesc = stringResource(R.string.settings_wallpaper_delete)
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .clickable(role = Role.Button) {
                                            onRequestDeletePhoto(id)
                                        }
                                        .semantics { contentDescription = deleteDesc }
                                        .testTag("settings_wallpaper_delete_selected"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(26.dp)
                                            .clip(CircleShape)
                                            .background(look.danger.copy(alpha = 0.92f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = GlassIcons.Trash,
                                            contentDescription = null,
                                            tint = Color.White,
                                            modifier = Modifier.size(13.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                repeat(3 - rowIds.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }

        // Section 3: Gallery picker & delete selected
        if (canPickWallpaper) {
            val pickerShape = RoundedCornerShape(14.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(pickerShape)
                    .background(look.pillSurface)
                    .border(1.dp, look.rimLo, pickerShape)
                    .tvFocusable(
                        shape = pickerShape,
                        scaleOnFocus = 1.02f,
                        enabled = !isImportingWallpaper,
                        onClick = onLaunchGalleryPicker
                    )
                    .testTag("settings_wallpaper_pick_gallery")
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = GlassIcons.Photo,
                    contentDescription = null,
                    tint = look.accent,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_wallpaper_pick_gallery),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(
                            if (isImportingWallpaper) R.string.settings_wallpaper_importing
                            else R.string.settings_wallpaper_pick_gallery_desc
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                }
                if (isImportingWallpaper) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = look.accent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (isTv && settings.glass.wallpaperImage in wallpaperIds) {
            val activePhotoId = settings.glass.wallpaperImage
            GlassCapsuleButton(
                text = stringResource(R.string.settings_wallpaper_delete),
                icon = GlassIcons.Trash,
                tint = look.danger,
                onClick = { onRequestDeletePhoto(activePhotoId) },
                modifier = Modifier.testTag("settings_wallpaper_delete_tv_button")
            )
        }

        // Section 4: Sync theme colors + reduce transparency hint
        val hasSelectedPhoto = settings.glass.wallpaperImage.isNotBlank() &&
            settings.glass.wallpaperImage in wallpaperIds
        if (hasSelectedPhoto) {
            GlassDivider()
            GlassSwitchRow(
                title = stringResource(R.string.settings_wallpaper_sync_theme),
                subtitle = stringResource(R.string.settings_wallpaper_sync_theme_desc),
                icon = GlassIcons.Palette,
                checked = settings.glass.wallpaperSyncTheme,
                onCheckedChange = { checked ->
                    onUpdateSettings { it.copy(glass = it.glass.copy(wallpaperSyncTheme = checked)) }
                },
                modifier = Modifier.testTag("settings_wallpaper_sync_switch")
            )
        }

        if (settings.glass.reduceTransparency && hasSelectedPhoto) {
            Text(
                text = stringResource(R.string.settings_wallpaper_reduce_transparency_hint),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted
            )
        }
    }
}
