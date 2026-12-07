package an.antigem.ui.teams

import an.antigem.data.teams.Member
import an.antigem.data.teams.MemberLook
import an.antigem.data.teams.TeamCore
import an.antigem.data.teams.health.MemberHealth
import an.antigem.domain.model.Conversation
import an.antigem.i18n.L
import an.antigem.ui.chat.ChatViewModel
import an.antigem.ui.components.PetPreview
import an.antigem.ui.components.pet.PetKind
import an.antigem.ui.components.pet.PetLook
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

// Merged from MemberFace.kt
/** A member's state as its face's ring shows it (docs/teams/02-runtime.md § Member states). */
enum class FaceState { READY, WORKING, CANT_WORK, PAUSED }

/** The kinds a member can wear (picture pets come later: their art is heavy for a list). */
val MEMBER_PETS = listOf(PetKind.GEMMY, PetKind.KITSU, PetKind.FROST, PetKind.BEEP, PetKind.MOCHI, PetKind.CINDER, PetKind.MIST, PetKind.LOTL)

/** A still face: the member's pet holding one pose (no frames), or its emoji on its colour. Decoration only for TalkBack. */
@Composable
fun MemberFace(member: Member, size: Dp, state: FaceState = FaceState.READY, modifier: Modifier = Modifier) {
    val ring = when (state) {
        FaceState.WORKING -> MaterialTheme.colorScheme.primary
        FaceState.CANT_WORK -> Color(0xFF9CA3AF)
        FaceState.PAUSED -> Color(0xFF9CA3AF).copy(alpha = 0.5f)
        FaceState.READY -> Color.Transparent
    }
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(2.dp, ring, CircleShape)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        FaceArt(member.look, size, member.name)
        if (state == FaceState.CANT_WORK) {
            Box(Modifier.align(Alignment.BottomEnd).size(size / 3.2f).clip(CircleShape).background(Color(0xFFF59E0B)), contentAlignment = Alignment.Center) {
                Text("!", fontSize = (size.value / 5).sp, color = Color.White)
            }
        }
    }
}

@Composable
fun FaceArt(look: MemberLook, size: Dp, name: String) {
    if (look.kind == "emoji" && look.emoji.isNotBlank()) {
        Text(look.emoji, fontSize = (size.value * 0.5f).sp)
        return
    }
    val kind = remember(look.pet) { runCatching { PetKind.valueOf(look.pet) }.getOrDefault(PetKind.GEMMY) }
    if (kind == PetKind.PACK) {
        Text(name.take(1).uppercase(), fontSize = (size.value * 0.45f).sp)
        return
    }
    PetPreview(
        kind = kind,
        look = PetLook(palette = look.colorSet),
        modifier = Modifier.size(size),
        // the pet is drawn at a fixed size: small faces (the chat list's 19 dp) zoom out to keep the 30 dp framing
        zoom = if (size < 30.dp) 1.25f * size.value / 30f else 1.25f,
        interactive = false,
        showBubble = false,
        haptics = false,
        live = false
    )
}

fun faceStateOf(memberId: String, paused: Boolean, working: Boolean, healthOk: Boolean) = when {
    paused -> FaceState.PAUSED
    working -> FaceState.WORKING
    !healthOk -> FaceState.CANT_WORK
    else -> FaceState.READY
}

// Merged from MemberStrip.kt
/** The member strip on a member's chat (docs/teams/08-ui.md § A DM): face, name, role, state; tap → the member's page. */
@Composable
fun TeamMemberStrip(vm: ChatViewModel, chatId: String?) {
    val version by TeamCore.version.collectAsState()
    val pending by TeamCore.pending.collectAsState()
    val m = remember(chatId, version, pending) { if (TeamCore.attached) TeamCore.memberOfChat(chatId) else null } ?: return
    val h = remember(m, version) { MemberHealth.check(vm, m) }
    val working = remember(m.id, version) { TeamCore.isWorking(m.id) }
    val isNew = chatId != null && chatId in pending
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { TeamsNav.open(m.id) }.padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MemberFace(m, 30.dp, faceStateOf(m.id, m.paused, working, h.ok))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(listOf(m.name, m.role).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    isNew -> L.teams.memberStrip.newChatWithNameYourFirst(m.name)
                    m.paused -> L.common.paused
                    working -> TeamCore.stateLine(m.id).replaceFirstChar { it.uppercase() }
                    !h.ok -> L.teams.memberStrip.cantWorkReason(h.reason)
                    else -> L.teams.memberStrip.teamMemberAgentname(MemberHealth.agentName(m.agentKind))
                },
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (!h.ok && !m.paused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** In an empty new chat: "or chat with a member" faces; picking one turns this chat into that member's new chat. */
@Composable
fun TeamMemberPickerRow(vm: ChatViewModel, modifier: Modifier = Modifier) {
    val members by TeamCore.members.collectAsState()
    if (!TeamCore.attached || members.isEmpty()) return
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(L.teams.memberStrip.orChatWithATeamMember, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), modifier = Modifier.padding(top = 6.dp)) {
            items(members, key = { it.id }) { m ->
                Column(
                    Modifier
                        .clickable(role = Role.Button) { scope.launch { TeamsNav.startChatWith(vm, m) } }
                        .semantics { onClick(label = L.teams.memberStrip.chatWithName(m.name)) { scope.launch { TeamsNav.startChatWith(vm, m) }; true } }
                        .padding(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    MemberFace(m, 40.dp)
                    Text(m.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.size(width = 56.dp, height = 18.dp))
                }
            }
        }
    }
}

// Merged from TeamChatMenu.kt
/** A chat handed to a member from the chat's ⋮ menu (docs/teams/03-conversations.md § DMs). */
object TeamChatMenu {
    data class Action(val adopt: Boolean, val conv: Conversation, val task: Boolean = false)
    val action = MutableStateFlow<Action?>(null)
}

/** The Teams items of a chat's ⋮ menu: "Continue with a member…" and "Make this chat a member's…". */
@Composable
fun TeamChatMenuItems(conv: Conversation, onClose: () -> Unit) {
    val members by TeamCore.members.collectAsState()
    if (!TeamCore.attached || members.isEmpty() || conv.readOnly) return
    val owner = TeamCore.memberOfChat(conv.id)
    if (owner != null) {
        // a member's chat: continue it in a fresh chat that starts with a summary (docs/teams/02-runtime.md § Fresh chats)
        HorizontalDivider(modifier = Modifier, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
        DropdownMenuItem(
            text = { Text(L.teams.teamChatMenu.startFreshNow, fontSize = 13.5.sp) },
            leadingIcon = { Icon(Icons.Outlined.Groups, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onClose()
                if (TeamCore.startFreshNext(conv.id)) an.antigem.ui.components.AppToastHelper.showToast(
                    L.teams.teamChatMenu.yourNextMessageContinuesInA, an.antigem.ui.components.ChatToastType.INFO)
            }
        )
        return
    }
    HorizontalDivider(modifier = Modifier, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    DropdownMenuItem(
        text = { Text(L.teams.teamChatMenu.continueWithAMember, fontSize = 13.5.sp) },
        leadingIcon = { Icon(Icons.Outlined.Groups, contentDescription = null, modifier = Modifier.size(18.dp)) },
        onClick = { onClose(); TeamChatMenu.action.value = TeamChatMenu.Action(adopt = false, conv = conv) }
    )
    DropdownMenuItem(
        text = { Text(L.teams.teamChatMenu.giveAsTask, fontSize = 13.5.sp) },
        leadingIcon = { Icon(Icons.Outlined.Groups, contentDescription = null, modifier = Modifier.size(18.dp)) },
        onClick = { onClose(); TeamChatMenu.action.value = TeamChatMenu.Action(adopt = false, conv = conv, task = true) }
    )
    if (members.any { it.agentKind == conv.agent }) DropdownMenuItem(
        text = { Text(L.teams.teamChatMenu.makeThisChatAMembers, fontSize = 13.5.sp) },
        leadingIcon = { Icon(Icons.Outlined.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp)) },
        onClick = { onClose(); TeamChatMenu.action.value = TeamChatMenu.Action(adopt = true, conv = conv) }
    )
}

/** The member picker those items open (lives on the chat screen: the menu itself closes first). */
@Composable
fun TeamChatMenuDialogs(vm: ChatViewModel) {
    val action by TeamChatMenu.action.collectAsState()
    val a = action ?: return
    if (a.task) {
        val msgs = if (vm.currentConversation.value?.id == a.conv.id) vm.messages.value else emptyList()
        val tail = remember(a) { an.antigem.data.teams.run.FreshChats.transcriptOf(msgs, maxChars = 6_000) }
        NewTaskDialog(presetBrief = L.teams.teamChatMenu.takeOverTheWorkOfMy(a.conv.title.take(60), tail),
            onDismiss = { TeamChatMenu.action.value = null }, onCreated = { TeamsNav.openTask(it) })
        return
    }
    val members by TeamCore.members.collectAsState()
    val choices = if (a.adopt) members.filter { it.agentKind == a.conv.agent } else members
    MemberPickDialog(choices, onDismiss = { TeamChatMenu.action.value = null }) { m ->
        TeamChatMenu.action.value = null
        if (a.adopt) {
            TeamCore.adoptChat(a.conv.id, m.id)
                .onSuccess { an.antigem.ui.components.AppToastHelper.showToast(L.teams.teamChatMenu.thisChatIsNowNameS(m.name), an.antigem.ui.components.ChatToastType.INFO) }
                .onFailure { an.antigem.ui.components.AppToastHelper.showToast(it.message ?: L.teams.teamChatMenu.couldNotHandOverTheChat, an.antigem.ui.components.ChatToastType.ERROR) }
        } else {
            val msgs = if (vm.currentConversation.value?.id == a.conv.id) vm.messages.value else emptyList()
            TeamCore.continueWith(m.id, a.conv, msgs)
        }
    }
}
