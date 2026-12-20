package com.portalhacks.frame

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val LightTealAccent = Color(0xFF488284)
private val LightPopoverBg = Color(0xFFFBFAF9)
private val LightCardBg = Color(0xFFEFEDE9)
private val LightRowBg = Color(0xFFFFFFFF)
private val LightRailBg = Color(0xFFE8E6E1)
private val LightBorder = Color(0xFFE3E0DA)
private val LightTextPrimary = Color(0xFF444444)
private val LightTextSecondary = Color(0xFF5D6066)

data class SpeakerOption(
    val id: String,
    val name: String,
    val subtitle: String,
    val volumePercent: Int?,
    val isActive: Boolean,
    val isPlaying: Boolean,
    val isSendspin: Boolean,
    val ip: String? = null,
    val uuid: String = "",
    val coordinatorUuid: String = "",
    val isJoinedToActive: Boolean = false,
)

@Composable
fun SpeakerPickerOverlay(
    speakers: List<SpeakerOption>,
    pendingGroupMemberIds: Set<String> = emptySet(),
    onSelectSpeaker: (SpeakerOption) -> Unit,
    onToggleGroupMember: (member: SpeakerOption, join: Boolean) -> Unit,
    onVolumeChange: (speaker: SpeakerOption, volumePct: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeOption = speakers.firstOrNull { it.isActive } ?: speakers.firstOrNull()
    val sonosGroupCandidates = remember(speakers, activeOption) {
        if (activeOption == null || activeOption.isSendspin) {
            emptyList()
        } else {
            speakers.filter { !it.isSendspin }
        }
    }
    val otherSpeakers = remember(speakers, activeOption) {
        if (activeOption == null) speakers else speakers.filter { it.id != activeOption.id }
    }
    var groupExpanded by remember(activeOption?.id, sonosGroupCandidates.size) {
        mutableStateOf(sonosGroupCandidates.size > 1)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x55000000))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 420.dp, max = 520.dp)
                .heightIn(max = 600.dp)
                .padding(24.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(24.dp),
            color = LightPopoverBg,
            border = BorderStroke(1.dp, LightBorder),
            shadowElevation = 20.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Speakers",
                            color = LightTextPrimary,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Choose the speaker to play on",
                            color = LightTextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(LightRailBg),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Speakers",
                            tint = LightTextPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                if (activeOption == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Searching for Sonos speakers on Wi-Fi…",
                            color = LightTextSecondary,
                            fontSize = 14.sp,
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item(key = "playing_on_section") {
                            Text(
                                text = "PLAYING ON",
                                color = LightTextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.2.sp,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                            PlayingOnCard(
                                active = activeOption,
                                groupCandidates = sonosGroupCandidates,
                                pendingGroupMemberIds = pendingGroupMemberIds,
                                groupExpanded = groupExpanded,
                                onToggleGroupExpand = { groupExpanded = !groupExpanded },
                                onToggleGroupMember = onToggleGroupMember,
                                onVolumeChange = { pct -> onVolumeChange(activeOption, pct) },
                            )
                        }

                        if (otherSpeakers.isNotEmpty()) {
                            item(key = "other_speakers_header") {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "OTHER SPEAKERS",
                                    color = LightTextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.2.sp,
                                )
                            }
                            items(otherSpeakers, key = { it.id }) { speaker ->
                                OtherSpeakerRow(
                                    option = speaker,
                                    onClick = { onSelectSpeaker(speaker) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayingOnCard(
    active: SpeakerOption,
    groupCandidates: List<SpeakerOption>,
    pendingGroupMemberIds: Set<String> = emptySet(),
    groupExpanded: Boolean,
    onToggleGroupExpand: () -> Unit,
    onToggleGroupMember: (SpeakerOption, Boolean) -> Unit,
    onVolumeChange: (Int) -> Unit,
) {
    val joinedNames = groupCandidates.filter { it.isJoinedToActive && !isSameSonosRoom(it, active) }.map { it.name }
    val groupMemberCount = groupCandidates.count { it.isJoinedToActive }.coerceAtLeast(1)
    val displayTitle = if (joinedNames.isNotEmpty()) {
        "${active.name} + ${joinedNames.joinToString(", ")}"
    } else {
        active.name
    }
    var sliderVal by remember(active.id, active.volumePercent) {
        mutableFloatStateOf((active.volumePercent ?: 30).toFloat())
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = LightCardBg,
        border = BorderStroke(1.2.dp, LightTealAccent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(LightTealAccent),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayTitle,
                        color = LightTextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = active.subtitle,
                        color = LightTextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (groupCandidates.size > 1) {
                    Surface(
                        onClick = onToggleGroupExpand,
                        shape = RoundedCornerShape(16.dp),
                        color = if (groupExpanded || joinedNames.isNotEmpty()) LightTealAccent else LightPopoverBg,
                        border = BorderStroke(1.dp, if (groupExpanded || joinedNames.isNotEmpty()) LightTealAccent else LightBorder),
                    ) {
                        Text(
                            text = if (joinedNames.isNotEmpty()) "Group (${joinedNames.size + 1})" else "Group",
                            color = if (groupExpanded || joinedNames.isNotEmpty()) Color.White else LightTextPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (active.volumePercent != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Volume",
                        color = LightTextSecondary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Slider(
                        value = sliderVal,
                        onValueChange = { sliderVal = it },
                        onValueChangeFinished = { onVolumeChange(sliderVal.roundToInt()) },
                        valueRange = 0f..100f,
                        colors = SliderDefaults.colors(
                            thumbColor = LightTealAccent,
                            activeTrackColor = LightTealAccent,
                            inactiveTrackColor = LightBorder,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${sliderVal.roundToInt()}%",
                        color = LightTextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(38.dp),
                    )
                }
            }

            AnimatedVisibility(visible = groupExpanded && groupCandidates.size > 1) {
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    HorizontalDivider(color = LightBorder, thickness = 1.dp)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Group Sonos rooms",
                        color = LightTextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    for (candidate in groupCandidates) {
                        val memberKey = candidate.uuid.ifEmpty { candidate.id }
                        val isPending = memberKey in pendingGroupMemberIds
                        val rowEnabled = isGroupMemberRowEnabled(
                            candidate = candidate,
                            active = active,
                            groupMemberCount = groupMemberCount,
                            isPending = isPending,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = rowEnabled) {
                                    onToggleGroupMember(candidate, !candidate.isJoinedToActive)
                                }
                                .padding(vertical = 4.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = candidate.isJoinedToActive,
                                enabled = rowEnabled,
                                onCheckedChange = { checked ->
                                    onToggleGroupMember(candidate, checked)
                                },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = LightTealAccent,
                                    uncheckedColor = LightTextSecondary,
                                    checkmarkColor = Color.White,
                                ),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = candidate.name,
                                color = LightTextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            if (isPending) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = LightTealAccent,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            if (candidate.volumePercent != null) {
                                Text(
                                    text = "${candidate.volumePercent}%",
                                    color = LightTextSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OtherSpeakerRow(
    option: SpeakerOption,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(LightRowBg)
            .border(1.dp, LightBorder, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(if (option.isPlaying) Color(0xFF2E9E5B) else Color(0xFF9EA6AA)),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = option.name,
                color = LightTextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = option.subtitle,
                color = LightTextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (option.volumePercent != null) {
            Text(
                text = "${option.volumePercent}%",
                color = LightTextSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

internal fun isSameSonosRoom(a: SpeakerOption, b: SpeakerOption): Boolean =
    if (a.uuid.isNotEmpty() && b.uuid.isNotEmpty()) a.uuid == b.uuid else a.ip == b.ip

internal fun isGroupMemberRowEnabled(
    candidate: SpeakerOption,
    active: SpeakerOption,
    groupMemberCount: Int,
    isPending: Boolean,
): Boolean {
    if (isPending) return false
    val coordUuid = active.coordinatorUuid.ifEmpty { active.uuid }
    val isCoordinator = (candidate.uuid.isNotEmpty() && coordUuid.isNotEmpty() && candidate.uuid == coordUuid) ||
        (isSameSonosRoom(candidate, active) && active.uuid == coordUuid)
    return !(isCoordinator && groupMemberCount <= 1)
}
