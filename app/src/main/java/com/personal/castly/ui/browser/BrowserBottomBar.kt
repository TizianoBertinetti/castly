package com.personal.castly.ui.browser

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RemoveModerator
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.tour.TourTarget
import com.personal.castly.ui.tour.tourTarget
import kotlin.math.abs

internal data class BrowserBarState(
    val url: String,
    val isLoading: Boolean,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
    val isFavorite: Boolean,
    val tabCount: Int,
    val desktopMode: Boolean,
    val adBlockActive: Boolean = false,
    val adBlockSiteHost: String? = null,
    val adBlockPausedOnSite: Boolean = false
)

internal data class BrowserBarActions(
    val onBack: () -> Unit,
    val onForward: () -> Unit,
    val onRefresh: () -> Unit,
    val onStop: () -> Unit,
    val onNavigate: (String) -> Unit,
    val onHome: () -> Unit,
    val onToggleFavorite: () -> Unit,
    val onOpenTabs: () -> Unit,
    val onNewTab: () -> Unit,
    val onSwitchTab: (Int) -> Unit,
    val onToggleDesktopMode: () -> Unit,
    val onShowRequestLog: (() -> Unit)?,
    val onToggleAdBlockSite: (() -> Unit)? = null
)

private data class UrlFieldCallbacks(
    val onValueChange: (TextFieldValue) -> Unit,
    val onFocusChanged: (Boolean) -> Unit,
    val onClear: () -> Unit,
    val onSubmit: () -> Unit
)

/** Barra del navegador: hasta 4 botones en reposo; al enfocar la dirección se expande a todo el ancho. */
@Composable
internal fun BrowserBottomBar(
    state: BrowserBarState,
    actions: BrowserBarActions
) {
    val displayUrl = remember(state.url) {
        state.url.removePrefix("https://").removePrefix("http://").removePrefix("www.")
    }
    var isEditingUrl by remember { mutableStateOf(false) }
    var fieldValue by remember { mutableStateOf(TextFieldValue(displayUrl)) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    // Solo sincroniza desde el navegador cuando el usuario no está escribiendo
    LaunchedEffect(displayUrl, isEditingUrl) {
        if (!isEditingUrl) {
            fieldValue = TextFieldValue(displayUrl, TextRange(displayUrl.length))
        }
    }

    BackHandler(enabled = isEditingUrl) {
        isEditingUrl = false
        focusManager.clearFocus()
    }

    fun submitUrl() {
        val typed = fieldValue.text
        isEditingUrl = false
        focusManager.clearFocus()
        AppSettings.resolveInput(typed)?.let(actions.onNavigate)
    }

    val fieldCallbacks = UrlFieldCallbacks(
        onValueChange = { fieldValue = it },
        onFocusChanged = { focused ->
            if (focused && !isEditingUrl) {
                isEditingUrl = true
                val editable = state.url.takeIf { it.isNotBlank() } ?: displayUrl
                fieldValue = TextFieldValue(editable, TextRange(0, editable.length))
            } else if (!focused && isEditingUrl) {
                isEditingUrl = false
            }
        },
        onClear = { fieldValue = TextFieldValue("") },
        onSubmit = ::submitUrl
    )

    Column {
        HorizontalDivider(thickness = 1.dp, color = Castly.colors.divider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Castly.colors.bar)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!isEditingUrl) {
                BrowserLeadingNavButtons(
                    canGoBack = state.canGoBack,
                    onHome = actions.onHome,
                    onBack = actions.onBack
                )
            }

            BrowserUrlPill(
                state = state,
                isEditingUrl = isEditingUrl,
                fieldValue = fieldValue,
                actions = actions,
                fieldCallbacks = fieldCallbacks,
                modifier = Modifier.weight(1f)
            )

            if (!isEditingUrl) {
                BrowserTabsButton(tabCount = state.tabCount, onOpenTabs = actions.onOpenTabs)
                Box {
                    IconButton(onClick = { showOverflowMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Más opciones", tint = MaterialTheme.colorScheme.onSurface)
                    }
                    BrowserOverflowMenu(
                        expanded = showOverflowMenu,
                        state = state,
                        actions = actions,
                        onDismiss = { showOverflowMenu = false }
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserLeadingNavButtons(
    canGoBack: Boolean,
    onHome: () -> Unit,
    onBack: () -> Unit
) {
    IconButton(onClick = onHome, modifier = Modifier.tourTarget(TourTarget.HOME_BUTTON)) {
        Icon(Icons.Default.Home, contentDescription = "Inicio", tint = MaterialTheme.colorScheme.onSurface)
    }
    IconButton(onClick = onBack, enabled = canGoBack) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = "Atrás",
            tint = if (canGoBack) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
        )
    }
}

@Composable
private fun BrowserUrlPill(
    state: BrowserBarState,
    isEditingUrl: Boolean,
    fieldValue: TextFieldValue,
    actions: BrowserBarActions,
    fieldCallbacks: UrlFieldCallbacks,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val isHttps = state.url.startsWith("https://", ignoreCase = true)
    val showAdBlockPaused = state.adBlockActive && state.adBlockPausedOnSite && actions.onToggleAdBlockSite != null
    val hasActiveStatusBadges = !isEditingUrl && (state.desktopMode || showAdBlockPaused)

    Row(
        modifier = modifier
            .padding(horizontal = 4.dp)
            .clip(CircleShape)
            .background(Castly.colors.field)
            .then(
                if (!isEditingUrl && state.tabCount > 1) {
                    Modifier.pointerInput(state.tabCount) {
                        var totalDrag = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { totalDrag = 0f },
                            onHorizontalDrag = { _, dragAmount -> totalDrag += dragAmount },
                            onDragEnd = {
                                if (abs(totalDrag) > 64f) {
                                    val dir = if (totalDrag > 0f) -1 else 1
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    actions.onSwitchTab(dir)
                                }
                            }
                        )
                    }
                } else {
                    Modifier
                }
            )
            .padding(
                start = 12.dp,
                end = if (isEditingUrl) 4.dp else if (hasActiveStatusBadges) 6.dp else 12.dp,
                top = if (isEditingUrl) 4.dp else if (hasActiveStatusBadges) 6.dp else 10.dp,
                bottom = if (isEditingUrl) 4.dp else if (hasActiveStatusBadges) 6.dp else 10.dp
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!isEditingUrl && isHttps) {
            Icon(
                Icons.Default.Lock,
                contentDescription = "Conexión segura HTTPS",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
        BasicTextField(
            value = fieldValue,
            onValueChange = fieldCallbacks.onValueChange,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                imeAction = ImeAction.Go,
                keyboardType = KeyboardType.Uri,
                autoCorrectEnabled = false
            ),
            keyboardActions = KeyboardActions(onGo = { fieldCallbacks.onSubmit() }),
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = "Dirección de la página" }
                .onFocusChanged { focus -> fieldCallbacks.onFocusChanged(focus.isFocused) }
        )
        if (isEditingUrl) {
            UrlPillEditingActions(
                hasText = fieldValue.text.isNotEmpty(),
                onClear = fieldCallbacks.onClear,
                onSubmit = fieldCallbacks.onSubmit
            )
        } else {
            UrlPillStatusBadges(
                desktopMode = state.desktopMode,
                showAdBlockPaused = showAdBlockPaused,
                onToggleDesktopMode = actions.onToggleDesktopMode,
                onToggleAdBlockSite = actions.onToggleAdBlockSite
            )
        }
    }
}

@Composable
private fun UrlPillEditingActions(
    hasText: Boolean,
    onClear: () -> Unit,
    onSubmit: () -> Unit
) {
    if (hasText) {
        IconButton(onClick = onClear, modifier = Modifier.size(36.dp)) {
            Icon(
                Icons.Default.Close,
                contentDescription = "Borrar dirección",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
    IconButton(onClick = onSubmit, modifier = Modifier.size(36.dp)) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowForward,
            contentDescription = "Ir",
            tint = Castly.colors.accentText,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun UrlPillStatusBadges(
    desktopMode: Boolean,
    showAdBlockPaused: Boolean,
    onToggleDesktopMode: () -> Unit,
    onToggleAdBlockSite: (() -> Unit)?
) {
    if (desktopMode) {
        Spacer(modifier = Modifier.width(4.dp))
        Surface(
            onClick = onToggleDesktopMode,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier
                .size(26.dp)
                .semantics { contentDescription = "Sitio de escritorio activo, tocar para volver a móvil" }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Default.DesktopWindows, contentDescription = null, modifier = Modifier.size(14.dp))
            }
        }
    }
    if (showAdBlockPaused && onToggleAdBlockSite != null) {
        Spacer(modifier = Modifier.width(4.dp))
        Surface(
            onClick = onToggleAdBlockSite,
            shape = CircleShape,
            color = Color(0x2AF59E0B),
            contentColor = Color(0xFFF59E0B),
            modifier = Modifier
                .size(26.dp)
                .semantics { contentDescription = "AdBlock pausado en este sitio, tocar para reactivar" }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Default.RemoveModerator, contentDescription = null, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
private fun BrowserTabsButton(
    tabCount: Int,
    onOpenTabs: () -> Unit
) {
    IconButton(
        onClick = onOpenTabs,
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = "Pestañas abiertas ($tabCount)"
        }
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .border(1.8.dp, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = tabCount.toString(),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                lineHeight = 11.sp
            )
        }
    }
}

@Composable
private fun BrowserOverflowMenu(
    expanded: Boolean,
    state: BrowserBarState,
    actions: BrowserBarActions,
    onDismiss: () -> Unit
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text(if (state.isFavorite) "Sacar de mis sitios" else "Guardar en mis sitios") },
            leadingIcon = {
                Icon(
                    imageVector = if (state.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = null,
                    tint = if (state.isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            onClick = { onDismiss(); actions.onToggleFavorite() }
        )
        if (state.canGoForward) {
            DropdownMenuItem(
                text = { Text("Adelante") },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null) },
                onClick = { onDismiss(); actions.onForward() }
            )
        }
        DropdownMenuItem(
            text = { Text(if (state.isLoading) "Detener carga" else "Recargar") },
            leadingIcon = { Icon(if (state.isLoading) Icons.Default.Close else Icons.Default.Refresh, contentDescription = null) },
            onClick = { onDismiss(); if (state.isLoading) actions.onStop() else actions.onRefresh() }
        )
        DropdownMenuItem(
            text = { Text("Nueva pestaña") },
            leadingIcon = { Icon(Icons.Default.Add, contentDescription = null) },
            onClick = { onDismiss(); actions.onNewTab() }
        )
        DropdownMenuItem(
            text = { Text(if (state.desktopMode) "Cambiar a sitio móvil" else "Sitio de escritorio") },
            leadingIcon = {
                Icon(
                    imageVector = if (state.desktopMode) Icons.Default.PhoneAndroid else Icons.Default.DesktopWindows,
                    contentDescription = null
                )
            },
            onClick = { onDismiss(); actions.onToggleDesktopMode() }
        )
        if (state.adBlockActive && state.adBlockSiteHost != null && actions.onToggleAdBlockSite != null) {
            DropdownMenuItem(
                text = {
                    Text(
                        if (state.adBlockPausedOnSite) "Reactivar AdBlock en ${state.adBlockSiteHost}"
                        else "Pausar AdBlock en ${state.adBlockSiteHost}"
                    )
                },
                leadingIcon = { Icon(Icons.Default.Shield, contentDescription = null) },
                onClick = { onDismiss(); actions.onToggleAdBlockSite.invoke() }
            )
        }
        if (actions.onShowRequestLog != null) {
            DropdownMenuItem(
                text = { Text("Pedidos de la página") },
                leadingIcon = { Icon(Icons.Default.BugReport, contentDescription = null) },
                onClick = { onDismiss(); actions.onShowRequestLog.invoke() }
            )
        }
    }
}
