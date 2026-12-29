package com.habitgame.ui.components

import android.app.Activity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.habitgame.ui.theme.readable
import com.habitgame.domain.sync.CloudSync
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SyncEntryPoint {
    fun cloudSync(): CloudSync
}

@Composable
fun rememberCloudSync(): CloudSync {
    val context = LocalContext.current
    return remember { EntryPointAccessors.fromApplication(context.applicationContext, SyncEntryPoint::class.java).cloudSync() }
}

/** Google's sign-in button: white, with the four-colour "G". */
@Composable
fun GoogleSignInButton(enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(52.dp),
        shape = RoundedCornerShape(26.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF1F1F1F)),
        border = BorderStroke(1.dp, Color(0xFFDADCE0))
    ) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = Color(0xFF4285F4))) { append("G") }
            },
            fontWeight = FontWeight.Black,
            fontSize = 20.sp
        )
        Spacer(Modifier.width(12.dp))
        Text("Sign in with Google", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    }
}

/** Under the sign-in button: what connecting Google pays. */
@Composable
fun SignInBonusNote(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        com.habitgame.ui.PackEmoji("🪙", 20.dp)
        Text(
            "Get ${com.habitgame.domain.engine.RewardManager.SIGN_IN_COINS} coins the first time you connect your Google account",
            color = com.habitgame.ui.theme.GoldCoin.readable(), fontWeight = FontWeight.SemiBold, fontSize = 13.sp
        )
    }
}

/** The Google account card: sign in, or who's signed in and whether progress is saved. */
@Composable
fun SyncSection(showSignOut: Boolean = true) {
    val sync = rememberCloudSync()
    val state by sync.state.collectAsState()
    val activity = LocalContext.current as? Activity
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when {
            !state.configured -> {
                Text("Cloud sync isn't switched on in this version yet.", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)
                Text(
                    "Once it's set up, you can sign in with Google to back up your progress and use it on all your phones. Until then, use Transfer progress below.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                )
            }
            !state.signedIn -> {
                Text(
                    "Sign in with Google to back up your progress and keep it the same on all your phones.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                )
                GoogleSignInButton(
                    enabled = !busy && activity != null,
                    onClick = {
                        busy = true; message = null
                        scope.launch { message = sync.signIn(activity!!); busy = false }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                SignInBonusNote()
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape)
                            .background(Brush.linearGradient(listOf(Color(0xFF4285F4), Color(0xFF34A853)))),
                        contentAlignment = Alignment.Center
                    ) { Text((state.name ?: state.email ?: "?").take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(state.name ?: "Signed in", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)
                        state.email?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                Text(
                    when {
                        state.syncing -> "☁️ Syncing…"
                        state.conflict != null -> "⚠️ Waiting for you to choose which progress to keep"
                        state.backupOverdue() -> "⚠️ Not backed up ${unsavedFor(state.unsavedSince!!)}: your latest progress is only on this phone"
                        state.confirmedAt != null -> "☁️ Backed up · last saved to your account ${relativeTime(state.confirmedAt!!)}"
                        state.lastSynced != null -> "☁️ In sync · last saved ${relativeTime(state.lastSynced!!)}"
                        else -> "☁️ Connecting…"
                    },
                    color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = sync::syncNow, enabled = !state.syncing, modifier = Modifier.weight(1f)) { Text("Sync now") }
                    if (showSignOut) OutlinedButton(
                        onClick = { scope.launch { busy = true; sync.signOut(); busy = false } },
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    ) { Text("Sign out") }
                }
                if (showSignOut) Text(
                    "Signing out keeps everything on this phone; your cloud copy stays in your Google account.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                )
            }
        }
        (message ?: state.error)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp) }
    }
}

/** The last step of the first-launch guide: sign in, or skip. */
@Composable
fun SignInStep(onDone: () -> Unit) {
    val sync = rememberCloudSync()
    val state by sync.state.collectAsState()
    val activity = LocalContext.current as? Activity
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    // Signed in: carry on into the app (any cloud progress loads by itself)
    LaunchedEffect(state.signedIn) { if (state.signedIn) onDone() }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("☁️", fontSize = 72.sp)
        Spacer(Modifier.height(20.dp))
        Text("Keep your progress safe", fontWeight = FontWeight.Bold, fontSize = 26.sp, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            "Sign in with Google to back up your levels, coins, streak, journal and savings, and keep them the same on every phone you use. Already used bits on another phone? Sign in and that progress comes to this phone.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(32.dp))
        GoogleSignInButton(
            enabled = !busy && activity != null,
            onClick = {
                busy = true; message = null
                scope.launch { message = sync.signIn(activity!!); busy = false }
            },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        SignInBonusNote()
        message?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Skip for now") }
        Text("You can sign in any time in Settings.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}

/**
 * Asks which progress to keep when this phone and the Google account disagree and one holds clearly less.
 * Nothing changes until a choice is made, and the copy not kept is saved as a backup.
 */
@Composable
fun SyncConflictHost() {
    val sync = rememberCloudSync()
    val state by sync.state.collectAsState()
    val conflict = state.conflict ?: return
    val phoneHasMore = conflict.account.isBehind(conflict.phone)
    AlertDialog(
        onDismissRequest = {},   // a choice has to be made
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text("Which progress do you want to keep?", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "This phone and your Google account have different progress. Nothing changes until you choose.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ProgressLine("📱 This phone", conflict.phone, more = phoneHasMore)
                ProgressLine(
                    "☁️ Your account", conflict.account, more = !phoneHasMore,
                    note = "Saved ${relativeTime(conflict.accountSavedAt)} by ${conflict.accountDevice}"
                )
                Text(
                    "The one you don't keep is saved as a backup in Settings → Manual sync.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(onClick = if (phoneHasMore) sync::keepThisPhone else sync::useAccount) {
                Text(if (phoneHasMore) "Keep this phone's" else "Use the account's", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = if (phoneHasMore) sync::useAccount else sync::keepThisPhone) {
                Text(if (phoneHasMore) "Use the account's" else "Keep this phone's")
            }
        }
    )
}

@Composable
private fun ProgressLine(label: String, progress: com.habitgame.domain.sync.ProgressSummary, more: Boolean, note: String? = null) {
    Column {
        Text(
            label + if (more) " · more progress" else "",
            fontWeight = FontWeight.SemiBold,
            color = if (more) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
        )
        val last = progress.lastActive.takeIf { it.isNotBlank() }?.let { iso ->
            runCatching { java.time.LocalDate.parse(iso).format(java.time.format.DateTimeFormatter.ofPattern("MMM d")) }.getOrDefault(iso)
        }
        Text(
            "${progress.activeDays} active days · level ${progress.level}" + (last?.let { " · last active $it" } ?: ""),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
        )
        note?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
}

/** On Home when changes here haven't reached the Google account for a while (see [com.habitgame.domain.sync.SyncState.backupOverdue]). */
@Composable
fun SyncWarningBanner() {
    val sync = rememberCloudSync()
    val state by sync.state.collectAsState()
    val since = state.unsavedSince ?: return
    GameCard {
        Text("⚠️ Not backed up ${unsavedFor(since)}", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
        Text(
            "Your latest progress is only on this phone so far. It goes to your Google account by itself as soon as it can.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
        )
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp) }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = sync::syncNow, enabled = !state.syncing, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.syncing) "Saving…" else "Save to my account now")
        }
    }
}

/** "for 14 h" or "since Dec 27". */
private fun unsavedFor(since: Long): String {
    val hours = (System.currentTimeMillis() - since) / (60 * 60_000)
    return if (hours < 24) "for $hours h"
    else "since " + java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(since))
}

private fun relativeTime(time: Long): String {
    val minutes = (System.currentTimeMillis() - time) / 60_000
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 24 * 60 -> "${minutes / 60} h ago"
        else -> java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(time))
    }
}
