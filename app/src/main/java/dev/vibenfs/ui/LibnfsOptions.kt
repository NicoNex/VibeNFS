package dev.vibenfs.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.vibenfs.R

/**
 * libnfs URL arguments the app exposes, with the value libnfs (or the app, for timeo and
 * autoreconnect) uses when the field is empty. Port, UID/GID and protocol have their own fields.
 */
internal enum class LibnfsOption(val key: String, val default: String, @param:StringRes val body: Int, val min: Int = Int.MIN_VALUE, val max: Int = Int.MAX_VALUE) {
    TIMEO("timeo", "100", R.string.opt_timeo, min = 100, max = Int.MAX_VALUE / 100), // libnfs multiplies by 100 in an int
    RETRANS("retrans", "2", R.string.opt_retrans, min = 0),
    AUTORECONNECT("autoreconnect", "3", R.string.opt_autoreconnect),
    DIRCACHE("dircache", "1", R.string.opt_dircache, min = 0),
    RSIZE("rsize", "1048576", R.string.opt_rsize, min = 1),
    WSIZE("wsize", "1048576", R.string.opt_wsize, min = 1),
    READDIR_BUFFER("readdir-buffer", "8192", R.string.opt_readdir_buffer, min = 1),
    TCP_SYNCNT("tcp-syncnt", "", R.string.opt_tcp_syncnt, min = 1);

    /** libnfs reads values with atoi, so anything but a number in range would silently become something else. */
    fun invalid(value: String) = value.isNotEmpty() && value.toIntOrNull()?.let { it !in min..max } ?: true
}

/** "timeo=150&dircache=0" -> {TIMEO=150, DIRCACHE=0}; keys the app doesn't expose are dropped. */
internal fun parseOptions(options: String): Map<LibnfsOption, String> =
    options.split('&').mapNotNull { pair ->
        val key = pair.substringBefore('=')
        LibnfsOption.entries.firstOrNull { it.key == key }?.let { it to pair.substringAfter('=', "") }
    }.filter { it.second.isNotEmpty() }.toMap()

/** Inverse of [parseOptions], in a stable order so an unchanged folder saves the same string. */
internal fun Map<LibnfsOption, String>.toOptions(): String =
    LibnfsOption.entries.filter { !this[it].isNullOrEmpty() }.joinToString("&") { "${it.key}=${this[it]}" }

/** One row per [LibnfsOption]: name, what it does, its default, and a reset of its own. */
@Composable
internal fun LibnfsOptionsSection(options: String, onChange: (String) -> Unit) {
    val values = parseOptions(options)
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.libnfs_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
        TextButton(onClick = { onChange("") }, enabled = values.isNotEmpty()) { Text(stringResource(R.string.reset_all)) }
    }
    LibnfsOption.entries.forEach { opt ->
        OptionRow(opt, values[opt].orEmpty()) { onChange((values + (opt to it)).toOptions()) }
    }
}

@Composable
private fun OptionRow(opt: LibnfsOption, value: String, onValue: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val error = opt.invalid(value)
    val default = opt.default.ifEmpty { stringResource(R.string.default_system) }
    Row(
        Modifier.clip(RoundedCornerShape(20.dp))
            .background(if (error) colors.errorContainer else colors.surfaceContainerLowest)
            .padding(start = 18.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            MonoLabel(opt.key, color = if (error) colors.onErrorContainer else colors.onSurface, size = 14, uppercase = false)
            Text(stringResource(opt.body), style = MaterialTheme.typography.bodySmall, color = if (error) colors.onErrorContainer else colors.onSurfaceVariant)
            MonoLabel(stringResource(R.string.default_value, default), size = 10)
        }
        MonoInput(
            value,
            // Digits, plus a leading minus for autoreconnect's "-1 = forever".
            { v -> onValue(v.filterIndexed { i, c -> c.isDigit() || (c == '-' && i == 0) }.take(10)) },
            Modifier.width(96.dp).semantics { contentDescription = opt.key },
            placeholder = default, keyboardType = KeyboardType.Number, size = 18, color = colors.primary, align = TextAlign.End,
        )
        IconButton(onClick = { onValue("") }, enabled = value.isNotEmpty()) {
            Icon(Icons.Rounded.Restore, stringResource(R.string.reset_one, opt.key))
        }
    }
}
