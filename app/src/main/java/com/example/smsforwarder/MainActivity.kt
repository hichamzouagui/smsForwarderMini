package com.example.smsforwarder

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/* ======================= MODELE ======================= */

enum class ForwardVia { SMS, WHATSAPP }
enum class MatchMode { ANY, ALL }

data class Rule(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val enabled: Boolean = true,
    val senderFilter: String = "",
    val keywordFilter: String = "",
    val matchMode: MatchMode = MatchMode.ANY,
    val forwardVia: ForwardVia = ForwardVia.SMS,
    val destination: String = ""
) {
    fun matches(sender: String, body: String): Boolean {
        if (!enabled) return false
        val hasSender = senderFilter.isNotBlank()
        val hasKeyword = keywordFilter.isNotBlank()
        if (!hasSender && !hasKeyword) return false

        val senderOk = hasSender && sender.contains(senderFilter.trim(), ignoreCase = true)
        val keywordOk = hasKeyword && body.contains(keywordFilter.trim(), ignoreCase = true)

        return when (matchMode) {
            MatchMode.ANY -> senderOk || keywordOk
            MatchMode.ALL -> (!hasSender || senderOk) && (!hasKeyword || keywordOk)
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("label", label); put("enabled", enabled)
        put("senderFilter", senderFilter); put("keywordFilter", keywordFilter)
        put("matchMode", matchMode.name); put("forwardVia", forwardVia.name)
        put("destination", destination)
    }

    companion object {
        fun fromJson(o: JSONObject): Rule = Rule(
            id = o.optString("id", UUID.randomUUID().toString()),
            label = o.optString("label", ""),
            enabled = o.optBoolean("enabled", true),
            senderFilter = o.optString("senderFilter", ""),
            keywordFilter = o.optString("keywordFilter", ""),
            matchMode = runCatching { MatchMode.valueOf(o.optString("matchMode", "ANY")) }
                .getOrDefault(MatchMode.ANY),
            forwardVia = runCatching { ForwardVia.valueOf(o.optString("forwardVia", "SMS")) }
                .getOrDefault(ForwardVia.SMS),
            destination = o.optString("destination", "")
        )
    }
}

/* ======================= STOCKAGE REGLES ======================= */

object RulesStore {
    private const val PREFS = "sms_forwarder_prefs"
    private const val KEY_RULES = "rules"
    private const val KEY_ENABLED = "forwarding_enabled"

    fun loadRules(context: Context): List<Rule> {
        val raw = prefs(context).getString(KEY_RULES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { Rule.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    fun saveRules(context: Context, rules: List<Rule>) {
        val arr = JSONArray(); rules.forEach { arr.put(it.toJson()) }
        prefs(context).edit().putString(KEY_RULES, arr.toString()).apply()
    }

    fun isForwardingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setForwardingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/* ======================= HISTORIQUES (LOGS) ======================= */

enum class TransferStatus { PENDING, SUCCESS, FAILED, NOTIFIED }

data class ReceivedEntry(
    val time: Long, val sender: String, val body: String,
    val matched: Boolean, val ruleLabel: String
)

data class TransferEntry(
    val id: String, val time: Long, val ruleLabel: String, val channel: String,
    val destination: String, val status: TransferStatus, val detail: String
)

object LogStore {
    private const val PREFS = "sms_forwarder_logs"
    private const val KEY_RECEIVED = "received"
    private const val KEY_TRANSFERS = "transfers"
    private const val MAX = 100

    fun addReceived(context: Context, e: ReceivedEntry) {
        val list = loadReceived(context).toMutableList()
        list.add(0, e)
        while (list.size > MAX) list.removeAt(list.size - 1)
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().apply {
                put("time", it.time); put("sender", it.sender); put("body", it.body)
                put("matched", it.matched); put("ruleLabel", it.ruleLabel)
            })
        }
        prefs(context).edit().putString(KEY_RECEIVED, arr.toString()).apply()
    }

    fun loadReceived(context: Context): List<ReceivedEntry> {
        val raw = prefs(context).getString(KEY_RECEIVED, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                ReceivedEntry(o.getLong("time"), o.optString("sender"), o.optString("body"),
                    o.optBoolean("matched"), o.optString("ruleLabel"))
            }
        }.getOrDefault(emptyList())
    }

    fun addTransfer(context: Context, e: TransferEntry) {
        val list = loadTransfers(context).toMutableList()
        list.add(0, e)
        while (list.size > MAX) list.removeAt(list.size - 1)
        save(context, list)
    }

    fun updateTransferStatus(context: Context, id: String, status: TransferStatus, detail: String) {
        val list = loadTransfers(context).map {
            if (it.id == id) it.copy(status = status, detail = detail) else it
        }
        save(context, list)
    }

    fun loadTransfers(context: Context): List<TransferEntry> {
        val raw = prefs(context).getString(KEY_TRANSFERS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                TransferEntry(
                    o.optString("id"), o.getLong("time"), o.optString("ruleLabel"),
                    o.optString("channel"), o.optString("destination"),
                    runCatching { TransferStatus.valueOf(o.optString("status", "PENDING")) }
                        .getOrDefault(TransferStatus.PENDING),
                    o.optString("detail")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun clearReceived(context: Context) =
        prefs(context).edit().remove(KEY_RECEIVED).apply()

    fun clearTransfers(context: Context) =
        prefs(context).edit().remove(KEY_TRANSFERS).apply()

    private fun save(context: Context, list: List<TransferEntry>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().apply {
                put("id", it.id); put("time", it.time); put("ruleLabel", it.ruleLabel)
                put("channel", it.channel); put("destination", it.destination)
                put("status", it.status.name); put("detail", it.detail)
            })
        }
        prefs(context).edit().putString(KEY_TRANSFERS, arr.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/* ======================= TRANSFERT ======================= */

object ForwardManager {
    private const val TAG = "ForwardManager"
    private const val CHANNEL_ID = "forward_channel"
    const val ACTION_SENT = "com.example.smsforwarder.SMS_SENT"
    private var notifId = 1000

    fun forward(context: Context, rule: Rule, sender: String, body: String, entryId: String) {
        val text = "De $sender :\n$body"
        when (rule.forwardVia) {
            ForwardVia.SMS -> sendSms(context, rule.destination, text, entryId)
            ForwardVia.WHATSAPP -> notifyWhatsApp(context, rule.destination, text)
        }
    }

    private fun sendSms(context: Context, destination: String, text: String, entryId: String) {
        if (destination.isBlank()) {
            LogStore.updateTransferStatus(context, entryId, TransferStatus.FAILED, "Destinataire vide")
            return
        }
        try {
                val sm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                context.getSystemService(SmsManager::class.java)
            else
                @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = sm.divideMessage(text)
            val sentIntent = Intent(context, SmsSentReceiver::class.java).apply {
                action = ACTION_SENT
                putExtra("entryId", entryId)
            }
            val pi = PendingIntent.getBroadcast(
                context, entryId.hashCode(), sentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (parts.size > 1) {
                val intents = ArrayList<PendingIntent>().apply { repeat(parts.size) { add(pi) } }
                sm.sendMultipartTextMessage(destination, null, parts, intents, null)
            } else {
                sm.sendTextMessage(destination, null, text, pi, null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Echec envoi SMS", e)
            LogStore.updateTransferStatus(context, entryId, TransferStatus.FAILED, "Erreur : ${e.message}")
        }
    }

    private fun notifyWhatsApp(context: Context, destination: String, text: String) {
        createChannel(context)
        val number = destination.filter { it.isDigit() }
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(text))
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage("com.whatsapp")
        }
        val pending = PendingIntent.getActivity(
            context, notifId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_action_email)
            .setContentTitle("Transferer vers WhatsApp")
            .setContentText("Appuyez pour envoyer a $destination")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH).build()
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(notifId++, notif)
        }.onFailure { Log.e(TAG, "Echec notification WhatsApp", it) }
    }

    private fun createChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Transferts WhatsApp", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }
}

/* ======================= RECEPTEUR RESULTAT ENVOI ======================= */

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val entryId = intent.getStringExtra("entryId") ?: return
        val ok = resultCode == Activity.RESULT_OK
        val detail = if (ok) "Envoye avec succes" else "Echec (code $resultCode)"
        LogStore.updateTransferStatus(
            context, entryId,
            if (ok) TransferStatus.SUCCESS else TransferStatus.FAILED, detail
        )
    }
}

/* ======================= RECEPTION SMS ======================= */

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val sender = messages[0].displayOriginatingAddress
            ?: messages[0].originatingAddress ?: ""
        val body = messages.joinToString("") { it.messageBody ?: "" }
        if (sender.isBlank() && body.isBlank()) return

        val rules = RulesStore.loadRules(context)
        val matches = rules.filter { it.matches(sender, body) }
        val matched = matches.isNotEmpty()
        val label = if (matched) matches.first().label.ifBlank { "(sans nom)" } else ""

        LogStore.addReceived(context, ReceivedEntry(System.currentTimeMillis(), sender, body, matched, label))

        if (!RulesStore.isForwardingEnabled(context)) return

        for (rule in matches) {
            val entryId = UUID.randomUUID().toString()
            val channel = if (rule.forwardVia == ForwardVia.SMS) "SMS" else "WhatsApp"
            val status = if (rule.forwardVia == ForwardVia.SMS) TransferStatus.PENDING else TransferStatus.NOTIFIED
            val detail = if (rule.forwardVia == ForwardVia.SMS) "Envoi en cours..." else "Notification affichee"
            LogStore.addTransfer(
                context,
                TransferEntry(entryId, System.currentTimeMillis(),
                    rule.label.ifBlank { "(sans nom)" }, channel, rule.destination, status, detail)
            )
            ForwardManager.forward(context, rule, sender, body, entryId)
        }
    }
}

/* ======================= INTERFACE ======================= */

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) { AppScreen() }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreen() {
    val context = LocalContext.current
    var rules by remember { mutableStateOf(RulesStore.loadRules(context)) }
    var forwardingEnabled by remember { mutableStateOf(RulesStore.isForwardingEnabled(context)) }
    var editing by remember { mutableStateOf<Rule?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var permissionsGranted by remember { mutableStateOf(hasRequiredPermissions(context)) }
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var refreshTick by remember { mutableStateOf(0) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionsGranted = hasRequiredPermissions(context) }

    fun persist(newRules: List<Rule>) {
        rules = newRules
        RulesStore.saveRules(context, newRules)
    }

    val tabs = listOf("Regles", "SMS recus", "Transferts")

    Scaffold(
        topBar = { TopAppBar(title = { Text("SMS Forwarder") }) },
        floatingActionButton = {
            if (selectedTab == 0) {
                FloatingActionButton(onClick = { editing = null; showEditor = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Ajouter")
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { i, t ->
                    Tab(selected = selectedTab == i,
                        onClick = { selectedTab = i; refreshTick++ },
                        text = { Text(t) })
                }
            }
            Box(modifier = Modifier.weight(1f)) {
                when (selectedTab) {
                    0 -> RulesTab(
                        rules = rules,
                        forwardingEnabled = forwardingEnabled,
                        permissionsGranted = permissionsGranted,
                        onToggleForwarding = {
                            forwardingEnabled = it
                            RulesStore.setForwardingEnabled(context, it)
                        },
                        onRequestPermissions = { permissionLauncher.launch(requiredPermissions()) },
                        onToggleRule = { rule, enabled ->
                            persist(rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it })
                        },
                        onEdit = { editing = it; showEditor = true },
                        onDelete = { persist(rules.filterNot { r -> r.id == it.id }) }
                    )
                    1 -> ReceivedTab(refreshTick) { refreshTick++ }
                    2 -> TransfersTab(refreshTick) { refreshTick++ }
                }
            }
        }
    }

    if (showEditor) {
        RuleEditorDialog(
            initial = editing,
            onDismiss = { showEditor = false },
            onSave = { saved ->
                val exists = rules.any { it.id == saved.id }
                persist(if (exists) rules.map { if (it.id == saved.id) saved else it } else rules + saved)
                showEditor = false
            }
        )
    }
}

@Composable
fun RulesTab(
    rules: List<Rule>, forwardingEnabled: Boolean, permissionsGranted: Boolean,
    onToggleForwarding: (Boolean) -> Unit, onRequestPermissions: () -> Unit,
    onToggleRule: (Rule, Boolean) -> Unit, onEdit: (Rule) -> Unit, onDelete: (Rule) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(8.dp)) }
        item {
            Card {
                Row(modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Transfert active", fontWeight = FontWeight.Bold)
                        Text("Transferer les SMS correspondant aux regles",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = forwardingEnabled, onCheckedChange = onToggleForwarding)
                }
            }
        }
        if (!permissionsGranted) {
            item {
                Card(colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Permissions requises", fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        Text("Acces aux SMS et envoi de SMS necessaires.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = onRequestPermissions) { Text("Accorder les permissions") }
                    }
                }
            }
        }
        item { Text("Regles", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
        if (rules.isEmpty()) {
            item { Text("Aucune regle. Appuyez sur + pour en creer une.",
                style = MaterialTheme.typography.bodyMedium) }
        }
        items(rules, key = { it.id }) { rule ->
            RuleCard(rule = rule,
                onToggle = { onToggleRule(rule, it) },
                onEdit = { onEdit(rule) }, onDelete = { onDelete(rule) })
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
fun RuleCard(rule: Rule, onToggle: (Boolean) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    Card {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rule.label.ifBlank { "(sans nom)" }, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f))
                Switch(checked = rule.enabled, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(4.dp))
            if (rule.senderFilter.isNotBlank())
                Text("Expediteur contient : ${rule.senderFilter}", style = MaterialTheme.typography.bodySmall)
            if (rule.keywordFilter.isNotBlank())
                Text("Texte contient : ${rule.keywordFilter}", style = MaterialTheme.typography.bodySmall)
            Text("Critere : " + if (rule.matchMode == MatchMode.ANY) "un des deux" else "les deux",
                style = MaterialTheme.typography.bodySmall)
            val canal = if (rule.forwardVia == ForwardVia.SMS) "SMS" else "WhatsApp"
            Text("Transfert : $canal -> ${rule.destination}", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Row {
                TextButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = null)
                    Spacer(Modifier.width(4.dp)); Text("Modifier")
                }
                TextButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = null)
                    Spacer(Modifier.width(4.dp)); Text("Supprimer")
                }
            }
        }
    }
}

@Composable
fun ReceivedTab(refreshTick: Int, onRefresh: () -> Unit) {
    val context = LocalContext.current
    val entries = remember(refreshTick) { LogStore.loadReceived(context) }
    LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Spacer(Modifier.height(8.dp)) }
        item { LogHeader("SMS recus (${entries.size})", onRefresh) { LogStore.clearReceived(context); onRefresh() } }
        if (entries.isEmpty()) {
            item { Text("Aucun SMS enregistre pour l'instant. Envoyez-vous un SMS de test.",
                style = MaterialTheme.typography.bodyMedium) }
        }
        items(entries) { e ->
            Card {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(e.sender.ifBlank { "(inconnu)" }, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f))
                        TagLabel(if (e.matched) "Correspond" else "Ignore",
                            if (e.matched) Color(0xFF2E7D32) else Color(0xFF757575))
                    }
                    Text(fmt(e.time), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(4.dp))
                    Text(e.body.take(200), style = MaterialTheme.typography.bodySmall)
                    if (e.matched && e.ruleLabel.isNotBlank())
                        Text("Regle : ${e.ruleLabel}", style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF2E7D32))
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
fun TransfersTab(refreshTick: Int, onRefresh: () -> Unit) {
    val context = LocalContext.current
    val entries = remember(refreshTick) { LogStore.loadTransfers(context) }
    LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Spacer(Modifier.height(8.dp)) }
        item { LogHeader("Transferts (${entries.size})", onRefresh) { LogStore.clearTransfers(context); onRefresh() } }
        if (entries.isEmpty()) {
            item { Text("Aucun transfert pour l'instant.", style = MaterialTheme.typography.bodyMedium) }
        }
        items(entries) { e ->
            Card {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${e.channel} -> ${e.destination}", fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f))
                        StatusBadge(e.status)
                    }
                    Text(fmt(e.time), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline)
                    Text("Regle : ${e.ruleLabel}", style = MaterialTheme.typography.bodySmall)
                    if (e.detail.isNotBlank())
                        Text(e.detail, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline)
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
fun LogHeader(title: String, onRefresh: () -> Unit, onClear: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, contentDescription = "Rafraichir") }
        TextButton(onClick = onClear) { Text("Vider") }
    }
}

@Composable
fun TagLabel(text: String, color: Color) {
    Surface(color = color, shape = MaterialTheme.shapes.small) {
        Text(text, color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
    }
}

@Composable
fun StatusBadge(status: TransferStatus) {
    val (label, color) = when (status) {
        TransferStatus.SUCCESS -> "Reussi" to Color(0xFF2E7D32)
        TransferStatus.FAILED -> "Echec" to Color(0xFFC62828)
        TransferStatus.PENDING -> "En cours" to Color(0xFFF9A825)
        TransferStatus.NOTIFIED -> "Notifie" to Color(0xFF1565C0)
    }
    TagLabel(label, color)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleEditorDialog(initial: Rule?, onDismiss: () -> Unit, onSave: (Rule) -> Unit) {
    val base = initial ?: Rule()
    var label by rememberSaveable { mutableStateOf(base.label) }
    var sender by rememberSaveable { mutableStateOf(base.senderFilter) }
    var keyword by rememberSaveable { mutableStateOf(base.keywordFilter) }
    var matchMode by rememberSaveable { mutableStateOf(base.matchMode) }
    var forwardVia by rememberSaveable { mutableStateOf(base.forwardVia) }
    var destination by rememberSaveable { mutableStateOf(base.destination) }

    val canSave = destination.isNotBlank() && (sender.isNotBlank() || keyword.isNotBlank())

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = canSave, onClick = {
                onSave(base.copy(
                    label = label.trim(), senderFilter = sender.trim(),
                    keywordFilter = keyword.trim(), matchMode = matchMode,
                    forwardVia = forwardVia, destination = destination.trim()
                ))
            }) { Text("Enregistrer") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
        title = { Text(if (initial == null) "Nouvelle regle" else "Modifier la regle") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = label, onValueChange = { label = it },
                    label = { Text("Nom (optionnel)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = sender, onValueChange = { sender = it },
                    label = { Text("Expediteur contient") },
                    placeholder = { Text("ex. +33612345678 ou Banque") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = keyword, onValueChange = { keyword = it },
                    label = { Text("Texte contient") },
                    placeholder = { Text("ex. code, facture...") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())

                Text("Declenchement", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = matchMode == MatchMode.ANY,
                        onClick = { matchMode = MatchMode.ANY }, label = { Text("Un des deux") })
                    FilterChip(selected = matchMode == MatchMode.ALL,
                        onClick = { matchMode = MatchMode.ALL }, label = { Text("Les deux") })
                }

                Text("Canal de transfert", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = forwardVia == ForwardVia.SMS,
                        onClick = { forwardVia = ForwardVia.SMS }, label = { Text("SMS") })
                    FilterChip(selected = forwardVia == ForwardVia.WHATSAPP,
                        onClick = { forwardVia = ForwardVia.WHATSAPP }, label = { Text("WhatsApp") })
                }

                OutlinedTextField(value = destination, onValueChange = { destination = it },
                    label = { Text("Destinataire (n0 de telephone)") },
                    placeholder = { Text("format international, ex. +33612345678") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())

                if (forwardVia == ForwardVia.WHATSAPP) {
                    Text("WhatsApp : une notification apparaitra a chaque message ; " +
                        "appuyez dessus pour confirmer l'envoi.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline)
                }
            }
        }
    )
}

private val timeFmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
private fun fmt(t: Long): String = timeFmt.format(Date(t))

private fun requiredPermissions(): Array<String> {
    val base = mutableListOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        base.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    return base.toTypedArray()
}

private fun hasRequiredPermissions(context: Context): Boolean =
    requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
