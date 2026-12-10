package dev.offlineconnect.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.offlineconnect.Graph
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.StoredMessage
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.proto.SMS_REQUEST_TTL_MS
import dev.offlineconnect.proto.SmsOutcome
import dev.offlineconnect.proto.SmsRequest
import dev.offlineconnect.proto.normalizeTestNumber
import dev.offlineconnect.sms.SmsGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class EmergencySmsState(
    val senderId: String, val label: String, val expiresAt: Long? = null, val expiryLabel: String = "Request expired",
)

@Composable
internal fun emergencySmsState(selfId: String?): EmergencySmsState? = dbState<EmergencySmsState?>(null, selfId) {
    if (selfId == null) return@dbState null
    val draft = Graph.smsDispatch.outgoing(selfId)
    if (draft != null) return@dbState EmergencySmsState(
        selfId, if (draft.location == null) "Getting current location" else "Waiting for an SMS relay",
        draft.expiresAt, "Request expired before finding an SMS relay",
    )
    val request = Graph.messages.latestSmsRequest(selfId) ?: return@dbState null
    val outcome = Graph.messages.smsReport(request.message)?.outcome
    val label = when (outcome) {
        SmsOutcome.SENT -> "Test SMS sent"
        SmsOutcome.REJECTED -> "The relay declined the request"
        SmsOutcome.FAILED -> "Test SMS failed"
        SmsOutcome.UNCONFIRMED -> "SMS send could not be confirmed"
        null -> when {
            request.receipts.any { it.peerId == request.message.recipientId } -> "Waiting for SMS confirmation"
            request.receipts.isNotEmpty() -> "Relaying the SMS request"
            else -> "Queued on this phone"
        }
    }
    EmergencySmsState(selfId, label, request.message.expiresAt.takeIf { outcome == null }, "Request expired without an SMS confirmation")
}?.takeIf { it.senderId == selfId }

@Composable
internal fun EmergencySmsAction(status: EmergencySmsState?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var expired by remember(status?.expiresAt) { mutableStateOf(status?.expiresAt?.let { it <= System.currentTimeMillis() } == true) }
    LaunchedEffect(status?.expiresAt) {
        val expiresAt = status?.expiresAt ?: return@LaunchedEffect
        delay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
        expired = true
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        if (status != null) {
            Surface(
                color = colors.surface, shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, colors.outlineVariant),
            ) {
                Text(
                    if (expired) status.expiryLabel else status.label, Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        ExtendedFloatingActionButton(
            onClick = onClick,
            modifier = Modifier.semantics { contentDescription = "Emergency text" },
            text = { Text("Emergency text", Modifier.clearAndSetSemantics { }) },
            icon = { LineIcon(Glyph.Alert, colors.inverseOnSurface, size = 21.dp) },
            containerColor = colors.inverseSurface, contentColor = colors.inverseOnSurface,
            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 2.dp),
        )
    }
}

@Composable
internal fun pendingSmsReview(selfId: String?): StoredMessage? {
    val request = dbState<StoredMessage?>(null, selfId) {
        selfId?.let { Graph.smsDispatch.nextReview(it, System.currentTimeMillis()) }
    }?.takeIf { it.recipientId == selfId }
    LaunchedEffect(request?.id) {
        if (request != null) {
            val expiresAt = minOf(request.expiresAt, request.storedAt + SMS_REQUEST_TTL_MS)
            delay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            Changes.bump()
        }
    }
    return request
}

@Composable
internal fun SmsReviewAction(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        color = colors.surface, border = BorderStroke(1.dp, colors.primary),
    ) {
        Row(
            Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LineIcon(Glyph.Alert, colors.primary)
            Text("Review test SMS request", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            LineIcon(Glyph.Next, colors.primary, size = 17.dp)
        }
    }
}

@Composable
internal fun SmsReviewDialog(
    me: Identity, message: StoredMessage, sender: String, onDismiss: () -> Unit, onReviewed: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val request = remember(message.id) { message.plainText?.let(SmsRequest::decode) }
    val supported = SmsGateway.supported(context)
    var busy by remember(message.id) { mutableStateOf(false) }
    var awaitingPermission by rememberSaveable(message.id) { mutableStateOf(false) }
    var error by remember(message.id) { mutableStateOf<String?>(null) }

    fun review(approved: Boolean) {
        busy = true
        scope.launch {
            try {
                val recorded = withContext(Dispatchers.IO) {
                    Graph.smsDispatch.review(message.id, me.deviceId, approved, System.currentTimeMillis())
                }
                Changes.bump()
                if (recorded) onReviewed(approved) else onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Could not save your decision. Try again."
            } finally {
                busy = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (awaitingPermission) {
            awaitingPermission = false
            if (granted) review(true)
            else error = "Allow SMS permission to send from this phone."
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy && !awaitingPermission) onDismiss() },
        title = { Text("Send test SMS?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Request from $sender · ${Identity.shortId(message.senderId)}")
                if (request != null) {
                    Text("Send to ${request.number}", style = MaterialTheme.typography.titleMedium)
                    Text(request.text)
                    Text("This phone will send the message when it has SMS service. Carrier charges may apply.")
                }
                val issue = error ?: when {
                    !supported -> "This phone cannot send carrier SMS."
                    request == null -> "This test SMS could not be read."
                    else -> null
                }
                if (issue != null) Text(issue, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(enabled = supported && request != null && !busy && !awaitingPermission, onClick = {
                if (SmsGateway.hasPermission(context)) review(true)
                else {
                    awaitingPermission = true
                    permission.launch(Manifest.permission.SEND_SMS)
                }
            }) { Text("Send test SMS") }
        },
        dismissButton = { TextButton(enabled = !busy && !awaitingPermission, onClick = { review(false) }) { Text("Decline") } },
    )
}

@Composable
internal fun EmergencyTestNumberDialog(current: String?, onDismiss: () -> Unit) {
    var number by rememberSaveable { mutableStateOf(current.orEmpty()) }
    val normalized = normalizeTestNumber(number)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Emergency test number") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("One tap on Emergency text sends a test SMS to this number. Enter a regular number with its country code.")
                OutlinedTextField(
                    number, { number = it.take(32) }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Test number") }, singleLine = true,
                    isError = number.isNotEmpty() && normalized == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                )
            }
        },
        confirmButton = {
            Button(enabled = normalized != null || number.isBlank(), onClick = {
                Graph.settings.setTestSmsNumber(normalized)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
