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
import android.os.Handler
import android.os.Looper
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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.UUID
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/* ======================= MODELE ======================= */

enum class ForwardVia { SMS, WHATSAPP, EMAIL }
enum class MatchMode { ANY, ALL }

data class Rule(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val enabled: Boolean = true,
    val senderFilter: String = "",
    val keywordFilter: String = "",
    val matchMode: MatchMode = MatchMode.ANY,
    val forwardVia: ForwardVia = ForwardVia.EMAIL,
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
            forwardVia = runCatching { ForwardVia.valueOf(o.optString("forwardVia", "EMAIL")) }
                .getOrDefault(ForwardVia.EMAIL),
            destination = o.optString("destination", "")
        )
    }
}

/* ======================= STOCKAGE REGLES ======================= */

object RulesStore {
    private const val PREFS = "sms_forwarder_prefs"
    private const val KEY_RULES = "rules"
    private const val KEY_ENABLED = "forwarding_enabled"
    private const val KEY_ACTIVE_UNTIL = "active_until"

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

    fun getActiveUntil(context: Context): Long =
        prefs(context).getLong(KEY_ACTIVE_UNTIL, 0L)

    fun setActiveUntil(context: Context, until: Long) {
        prefs(context).edit().putLong(KEY_ACTIVE_UNTIL, until).apply()
    }

    fun isForwardingActive(context: Context): Boolean =
        isForwardingEnabled(context) || System.currentTimeMillis() < getActiveUntil(context)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/* ======================= CONFIG EMAIL ======================= */

data class EmailConfig(
    val host: String = "smtp.gmail.com",
    val port: Int = 465,
    val useSsl: Boolean = true,
    val username: String = "",
    val password: String = "",
    val fromAddress: String = ""
) {
    fun isComplete() = host.isNotBlank() && port > 0 && username.isNotBlank() && password.isNotBlank()
}

object EmailStore {
    private const val PREFS = "sms_forwarder_email"

    fun load(context: Context): EmailConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return EmailConfig(
            host = p.getString("host", "smtp.gmail.com") ?: "smtp.gmail.com",
            port = p.getInt("port", 465),
            useSsl = p.getBoolean("useSsl", true),
            username = p.getString("username", "") ?: "",
            password = p.getString("password", "") ?: "",
            fromAddress = p.getString("fromAddress", "") ?: ""
        )
    }

    fun save(context: Context, c: EmailConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("host", c.host).putInt("port", c.port).putBoolean("useSsl", c.useSsl)
            .putString("username", c.username).putString("password", c.password)
            .putString("fromAddress", c.fromAddress).apply()
    }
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
            ForwardVia.EMAIL -> sendEmail(context, rule.destination, "SMS de $sender", text, entryId)
        }
    }

    private fun sendEmail(context: Context, to: String, subject: String, text: String, entryId: String) {
        val cfg = EmailStore.load(context)
        if (!cfg.isComplete()) {
            LogStore.updateTransferStatus(context, entryId, TransferStatus.FAILED,
                "Config email incomplete (onglet Email)")
            return
        }
        if (to.isBlank()) {
            LogStore.updateTransferStatus(context, entryId, TransferStatus.FAILED, "Destinataire vide")
            return
        }
        try {
            sendMail(cfg, to, subject, text)
            LogStore.updateTransferStatus(context, entryId, TransferStatus.SUCCESS, "Email envoye a $to")
        } catch (e: Exception) {
            Log.e(TAG, "Echec email", e)
            LogStore.updateTransferStatus(context, entryId, TransferStatus.FAILED, "Erreur : ${e.message}")
        }
    }

    fun sendMail(cfg: EmailConfig, to: String, subject: String, text: String) {
        val props = Properties().apply {
            put("mail.smtp.auth", "true")
            put("mail.smtp.host", cfg.host)
            put("mail.smtp.port", cfg.port.toString())
            put("mail.smtp.connectiontimeout", "15000")
            put("mail.smtp.timeout", "15000")
            put("mail.smtp.writetimeout", "15000")
            if (cfg.useSsl) {
                put("mail.smtp.ssl.enable", "true")
                put("mail.smtp.socketFactory.port", cfg.port.toString())
                put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
            } else {
                put("mail.smtp.starttls.enable", "true")
            }
        }
        val session = Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() = PasswordAuthentication(cfg.username, cfg.password)
        })
        val msg = MimeMessage(session)
        msg.setFrom(InternetAddress(cfg.fromAddress.ifBlank { cfg.username }))
        msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to))
        msg.subject = subject
        msg.setText(text, "UTF-8")
        Transport.send(msg)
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
                NotificationChannel(CHANNEL_ID, "Transferts", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }
}

/* ======================= RECEPTEUR RESULTAT ENVOI SMS ======================= */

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

        val pending = goAsync()
        Thread {
            try {
                val rules = RulesStore.loadRules(context)
                val matches = rules.filter { it.matches(sender, body) }
                val matched = matches.isNotEmpty()
                val label = if (matched) matches.first().label.ifBlank { "(sans nom)" } else ""

                LogStore.addReceived(context,
                    ReceivedEntry(System.currentTimeMillis(), sender, body, matched, label))

                if (RulesStore.isForwardingActive(context)) {
                    for (rule in matches) {
                        val entryId = UUID.randomUUID().toString()
                        val channel = when (rule.forwardVia) {
                            ForwardVia.SMS -> "SMS"
                            ForwardVia.WHATSAPP -> "WhatsApp"
                            ForwardVia.EMAIL -> "Email"
                        }
                        val status = if (rule.forwardVia == ForwardVia.WHATSAPP)
                            TransferStatus.NOTIFIED else TransferStatus.PENDING
                        val detail = when (rule.forwardVia) {
                            ForwardVia.WHATSAPP -> "Notification affichee"
                            ForwardVia.EMAIL -> "Envoi email en cours..."
                            ForwardVia.SMS -> "Envoi en cours..."
                        }
                        LogStore.addTransfer(context, TransferEntry(entryId, System.currentTimeMillis(),
                            rule.label.ifBlank { "(sans nom)" }, channel, rule.destination, status, detail))
                        ForwardManager.forward(context, rule, sender, body, entryId)
                    }
                }
            } catch (e: Exception) {
                Log.e("SmsReceiver", "Erreur traitement", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/* ======================= INTERFACE ======================= */

val BlueColors = lightColorScheme(
    primary = Color(0xFF1565C0),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD4E3FF),
    onPrimaryContainer = Color(0xFF001C3B),
    secondary = Color(0xFF1976D2),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCFE4FF),
    onSecondaryContainer = Color(0xFF001D36),
    background = Color(0xFFF7FAFF),
    onBackground = Color(0xFF1A1C1E),
    surface = Color(0xFFF7FAFF),
    onSurface = Color(0xFF1A1C1E),
    surfaceVariant = Color(0xFFDDE3EC),
    error = Color(0xFFC62828),
    onError = Color.White
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = BlueColors) {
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
    var activeUntil by remember { mutableStateOf(RulesStore.getActiveUntil(context)) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionsGranted = hasRequiredPermissions(context) }

    fun persist(newRules: List<Rule>) {
        rules = newRules
        RulesStore.saveRules(context, newRules)
    }

    val tabs = listOf("Regles", "Email", "Recus", "Transferts")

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
            ScrollableTabRow(selectedTabIndex = selectedTab, edgePadding = 0.dp) {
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
                        activeUntil = activeUntil,
                        nowMs = nowMs,
                        onActivateFor = { durationMs ->
                            val until = System.currentTimeMillis() + durationMs
                            activeUntil = until
                            RulesStore.setActiveUntil(context, until)
                        },
                        onStopTemporary = {
                            activeUntil = 0L
                            RulesStore.setActiveUntil(context, 0L)
                        },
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
                    1 -> EmailTab()
                    2 -> ReceivedTab(refreshTick) { refreshTick++ }
                    3 -> TransfersTab(refreshTick) { refreshTick++ }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RulesTab(
    rules: List<Rule>, forwardingEnabled: Boolean, permissionsGranted: Boolean,
    activeUntil: Long, nowMs: Long,
    onActivateFor: (Long) -> Unit, onStopTemporary: () -> Unit,
    onToggleForwarding: (Boolean) -> Unit, onRequestPermissions: () -> Unit,
    onToggleRule: (Rule, Boolean) -> Unit, onEdit: (Rule) -> Unit, onDelete: (Rule) -> Unit
) {
    val tempActive = !forwardingEnabled && activeUntil > nowMs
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
                        Text("Transfert active (permanent)", fontWeight = FontWeight.Bold)
                        Text("Transferer les SMS correspondant aux regles",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = forwardingEnabled, onCheckedChange = onToggleForwarding)
                }
            }
        }
        if (!forwardingEnabled) {
            item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Activation temporaire", fontWeight = FontWeight.Bold)
                        if (tempActive) {
                            Spacer(Modifier.height(4.dp))
                            Text("Actif encore ${fmtDuration(activeUntil - nowMs)}",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = onStopTemporary) { Text("Arreter maintenant") }
                        } else {
                            Text("Activer le transfert pour une duree, puis coupure automatique.",
                                style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                            val options = listOf(
                                "30 min" to 30L * 60_000,
                                "1h" to 60L * 60_000,
                                "2h" to 120L * 60_000,
                                "4h" to 240L * 60_000,
                                "8h" to 480L * 60_000
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                options.forEach { (lbl, ms) ->
                                    AssistChip(onClick = { onActivateFor(ms) }, label = { Text(lbl) })
                                }
                            }
                            CustomDurationRow(onActivateFor)
                        }
                    }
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
                        Text("Acces aux SMS necessaire pour lire les messages entrants.",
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
            val canal = when (rule.forwardVia) {
                ForwardVia.SMS -> "SMS"; ForwardVia.WHATSAPP -> "WhatsApp"; ForwardVia.EMAIL -> "Email"
            }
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
fun EmailTab() {
    val context = LocalContext.current
    val initial = remember { EmailStore.load(context) }
    var host by rememberSaveable { mutableStateOf(initial.host) }
    var port by rememberSaveable { mutableStateOf(initial.port.toString()) }
    var useSsl by rememberSaveable { mutableStateOf(initial.useSsl) }
    var username by rememberSaveable { mutableStateOf(initial.username) }
    var password by rememberSaveable { mutableStateOf(initial.password) }
    var from by rememberSaveable { mutableStateOf(initial.fromAddress) }
    var testTo by rememberSaveable { mutableStateOf("") }
    var status by remember { mutableStateOf("") }

    fun currentCfg() = EmailConfig(host.trim(), port.toIntOrNull() ?: 465, useSsl,
        username.trim(), password, from.trim())

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Compte expediteur (SMTP)", style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold)
        OutlinedTextField(host, { host = it }, label = { Text("Serveur SMTP") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(port, { port = it.filter { c -> c.isDigit() } },
            label = { Text("Port") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("SSL (recommande)", modifier = Modifier.weight(1f))
            Switch(checked = useSsl, onCheckedChange = { useSsl = it })
        }
        OutlinedTextField(username, { username = it }, label = { Text("Email expediteur") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it },
            label = { Text("Mot de passe d'application") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(from, { from = it },
            label = { Text("Adresse 'De' (optionnel)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())

        Button(onClick = {
            EmailStore.save(context, currentCfg())
            status = "Configuration enregistree."
        }, modifier = Modifier.fillMaxWidth()) { Text("Enregistrer") }

        HorizontalDivider()

        Text("Tester l'envoi", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        OutlinedTextField(testTo, { testTo = it }, label = { Text("Email de test (destinataire)") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            val cfg = currentCfg()
            EmailStore.save(context, cfg)
            status = "Envoi du test en cours..."
            Thread {
                val res = try {
                    ForwardManager.sendMail(cfg, testTo.trim(), "Test SMS Forwarder",
                        "Ceci est un email de test de SMS Forwarder.")
                    "Test envoye avec succes !"
                } catch (e: Exception) {
                    "Echec : ${e.message}"
                }
                Handler(Looper.getMainLooper()).post { status = res }
            }.start()
        }, modifier = Modifier.fillMaxWidth(), enabled = testTo.isNotBlank()) {
            Text("Envoyer un email de test")
        }

        if (status.isNotBlank()) {
            Text(status, style = MaterialTheme.typography.bodyMedium,
                color = if (status.startsWith("Echec")) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.primary)
        }

        HorizontalDivider()
        Text(
            "Astuce Gmail : activez la validation en 2 etapes sur votre compte Google, " +
                "puis creez un \"mot de passe d'application\" (16 caracteres) a coller dans le champ " +
                "mot de passe. Serveur smtp.gmail.com, port 465, SSL active.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline
        )
        Spacer(Modifier.height(24.dp))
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
    val destLabel = when (forwardVia) {
        ForwardVia.EMAIL -> "Email du destinataire"
        else -> "Destinataire (n0 de telephone)"
    }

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
                    FilterChip(selected = forwardVia == ForwardVia.EMAIL,
                        onClick = { forwardVia = ForwardVia.EMAIL }, label = { Text("Email") })
                    FilterChip(selected = forwardVia == ForwardVia.WHATSAPP,
                        onClick = { forwardVia = ForwardVia.WHATSAPP }, label = { Text("WhatsApp") })
                    FilterChip(selected = forwardVia == ForwardVia.SMS,
                        onClick = { forwardVia = ForwardVia.SMS }, label = { Text("SMS") })
                }

                OutlinedTextField(value = destination, onValueChange = { destination = it },
                    label = { Text(destLabel) },
                    singleLine = true, modifier = Modifier.fillMaxWidth())

                when (forwardVia) {
                    ForwardVia.EMAIL -> Text(
                        "Email : configurez d'abord le compte expediteur dans l'onglet Email.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    ForwardVia.WHATSAPP -> Text(
                        "WhatsApp : une notification apparaitra ; appuyez dessus pour confirmer l'envoi.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    ForwardVia.SMS -> Text(
                        "SMS : peut etre bloque par certains telephones (Samsung).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                }
            }
        }
    )
}

@Composable
fun CustomDurationRow(onActivateFor: (Long) -> Unit) {
    var minutes by rememberSaveable { mutableStateOf("") }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = minutes,
            onValueChange = { minutes = it.filter { c -> c.isDigit() }.take(5) },
            label = { Text("Minutes") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f)
        )
        Button(
            onClick = { (minutes.toLongOrNull() ?: 0L).let { if (it > 0) onActivateFor(it * 60_000) } },
            enabled = (minutes.toLongOrNull() ?: 0L) > 0
        ) { Text("Activer") }
    }
}

private fun fmtDuration(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
    else String.format("%02d:%02d", m, s)
}

private val timeFmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
private fun fmt(t: Long): String = timeFmt.format(Date(t))

private fun requiredPermissions(): Array<String> {
    val base = mutableListOf(Manifest.permission.RECEIVE_SMS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        base.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    return base.toTypedArray()
}

private fun hasRequiredPermissions(context: Context): Boolean =
    requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
