package com.example.smsforwarder

import android.Manifest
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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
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
        put("id", id)
        put("label", label)
        put("enabled", enabled)
        put("senderFilter", senderFilter)
        put("keywordFilter", keywordFilter)
        put("matchMode", matchMode.name)
        put("forwardVia", forwardVia.name)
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

/* ======================= STOCKAGE ======================= */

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
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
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

/* ======================= TRANSFERT ======================= */

object ForwardManager {
    private const val TAG = "ForwardManager"
    private const val CHANNEL_ID = "forward_channel"
    private var notifId = 1000

    fun forward(context: Context, rule: Rule, sender: String, body: String) {
        val text = "De $sender :\n$body"
        when (rule.forwardVia) {
            ForwardVia.SMS -> sendSms(rule.destination, text)
            ForwardVia.WHATSAPP -> notifyWhatsApp(context, rule.destination, text)
        }
    }

    private fun sendSms(destination: String, text: String) {
        if (destination.isBlank()) return
        runCatching {
            @Suppress("DEPRECATION")
            val sm = SmsManager.getDefault()
            val parts = sm.divideMessage(text)
            if (parts.size > 1) {
                sm.sendMultipartTextMessage(destination, null, parts, null, null)
            } else {
                sm.sendTextMessage(destination, null, text, null, null)
            }
        }.onFailure { Log.e(TAG, "Echec envoi SMS", it) }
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
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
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

/* ======================= RECEPTION SMS ======================= */

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!RulesStore.isForwardingEnabled(context)) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val sender = messages[0].displayOriginatingAddress
            ?: messages[0].originatingAddress ?: ""
        val body = messages.joinToString("") { it.messageBody ?: "" }
        if (sender.isBlank() && body.isBlank()) return

        for (rule in RulesStore.loadRules(context)) {
            if (rule.matches(sender, body)) {
                ForwardManager.forward(context, rule, sender, body)
            }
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

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionsGranted = hasRequiredPermissions(context) }

    fun persist(newRules: List<Rule>) {
        rules = newRules
        RulesStore.saveRules(context, newRules)
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("SMS Forwarder") }) },
        floatingActionButton = {
            FloatingActionButton(onClick = { editing = null; showEditor = true }) {
                Icon(Icons.Default.Add, contentDescription = "Ajouter")
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }
            item {
                Card {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Transfert active", fontWeight = FontWeight.Bold)
                            Text("Transferer les SMS correspondant aux regles",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = forwardingEnabled, onCheckedChange = {
                            forwardingEnabled = it
                            RulesStore.setForwardingEnabled(context, it)
                        })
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
                            Button(onClick = { permissionLauncher.launch(requiredPermissions()) }) {
                                Text("Accorder les permissions")
                            }
                        }
                    }
                }
            }
            item { Text("Regles", style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold) }
            if (rules.isEmpty()) {
                item { Text("Aucune regle. Appuyez sur + pour en creer une.",
                    style = MaterialTheme.typography.bodyMedium) }
            }
            items(rules, key = { it.id }) { rule ->
                RuleCard(
                    rule = rule,
                    onToggle = { enabled ->
                        persist(rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it })
                    },
                    onEdit = { editing = rule; showEditor = true },
                    onDelete = { persist(rules.filterNot { it.id == rule.id }) }
                )
            }
            item { Spacer(Modifier.height(80.dp)) }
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
                Text("Expediteur contient : ${rule.senderFilter}",
                    style = MaterialTheme.typography.bodySmall)
            if (rule.keywordFilter.isNotBlank())
                Text("Texte contient : ${rule.keywordFilter}",
                    style = MaterialTheme.typography.bodySmall)
            Text("Critere : " + if (rule.matchMode == MatchMode.ANY) "un des deux" else "les deux",
                style = MaterialTheme.typography.bodySmall)
            val canal = if (rule.forwardVia == ForwardVia.SMS) "SMS" else "WhatsApp"
            Text("Transfert : $canal -> ${rule.destination}",
                style = MaterialTheme.typography.bodySmall)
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
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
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
