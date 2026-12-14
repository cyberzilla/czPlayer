package com.czplayer.core.autoskip

sealed interface SkipCommand {
    data object None : SkipCommand
    data class SeekTo(
        val zone: SkipZone,
        val targetMs: Long,
        val showBlackoutCurtain: Boolean,
        val showUndoBanner: Boolean
    ) : SkipCommand

    data class CompletePlayback(
        val zone: SkipZone,
        val showBlackoutCurtain: Boolean
    ) : SkipCommand

    data class ShowPrompt(val zone: SkipZone) : SkipCommand
}

data class UndoSkipState(
    val zone: SkipZone,
    val returnPositionMs: Long,
    val expiresAtWallMs: Long
)

data class ZoneOverlayState(
    val isZoneMuted: Boolean = false,
    val isZoneBlurred: Boolean = false,
    val isCurtainActive: Boolean = false,
    val activePromptZone: SkipZone? = null,
    val pendingUndo: UndoSkipState? = null,
    val activeZoneLabel: String? = null
)

class AutoSkipController(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var allZones: List<SkipZone> = emptyList()
    private var activeZones: List<SkipZone> = emptyList()
    private var settings: AutoSkipSettings = AutoSkipSettings()

    private val bypassedZoneIds = mutableSetOf<String>()
    private var lastSeekZoneId: String? = null
    private var lastSeekWallMs: Long = 0L
    private var lastSeekTargetMs: Long = -1L

    private var pendingUndo: UndoSkipState? = null
    private var curtainActive: Boolean = false

    @Synchronized
    fun configure(zones: List<SkipZone>, newSettings: AutoSkipSettings) {
        allZones = zones.sortedBy { it.startMs }
        settings = newSettings
        activeZones = if (newSettings.enabled) allZones else emptyList()
        if (newSettings.profile == AutoSkipProfile.STRICT) {
            bypassedZoneIds.clear()
            pendingUndo = null
        }
    }

    @Synchronized
    fun getActiveZones(): List<SkipZone> = activeZones

    @Synchronized
    fun getAllZones(): List<SkipZone> = allZones

    @Synchronized
    fun getSettings(): AutoSkipSettings = settings

    @Synchronized
    fun shouldShowSeekbarMarkers(): Boolean =
        settings.enabled && settings.profile == AutoSkipProfile.CONVENIENCE

    @Synchronized
    fun shouldDisableScrubbingPreviewAt(positionMs: Long): Boolean {
        if (!settings.enabled || settings.profile != AutoSkipProfile.STRICT) return false
        return activeZones.any { it.contains(positionMs) }
    }

    @Synchronized
    fun onInitialLoad(durationMs: Long): SkipCommand {
        if (!settings.enabled || activeZones.isEmpty()) return SkipCommand.None
        val zeroZone = activeZones.firstOrNull { it.action == SkipAction.SKIP && it.startMs <= 150L }
            ?: return SkipCommand.None

        if (settings.profile == AutoSkipProfile.CONVENIENCE &&
            settings.convenienceBehavior == ConvenienceBehavior.PROMPT_BUTTON
        ) {
            return SkipCommand.ShowPrompt(zeroZone)
        }
        val now = clockMs()
        lastSeekZoneId = zeroZone.id
        lastSeekWallMs = now
        lastSeekTargetMs = zeroZone.endMs
        curtainActive = true
        return buildSkipCommand(zeroZone, durationMs, allowUndo = false)
    }

    @Synchronized
    fun onPlaybackPosition(
        positionMs: Long,
        durationMs: Long,
        playbackSpeed: Double = 1.0
    ): Pair<SkipCommand, ZoneOverlayState> {
        val now = clockMs()
        pendingUndo?.let {
            if (now > it.expiresAtWallMs) pendingUndo = null
        }

        if (!settings.enabled || activeZones.isEmpty()) {
            return SkipCommand.None to ZoneOverlayState(
                isCurtainActive = curtainActive,
                pendingUndo = pendingUndo
            )
        }

        val speed = playbackSpeed.coerceIn(0.25, 4.0)
        val lookahead = (settings.lookaheadMs * speed).toLong().coerceIn(50L, 450L)

        // Check SKIP zones with lookahead to prevent frame flash
        val skipCandidate = activeZones.firstOrNull { zone ->
            zone.action == SkipAction.SKIP &&
                zone.id !in bypassedZoneIds &&
                positionMs >= (zone.startMs - lookahead).coerceAtLeast(0L) &&
                positionMs < zone.endMs
        }

        var command: SkipCommand = SkipCommand.None
        var promptZone: SkipZone? = null

        if (skipCandidate != null) {
            val isSameRecentZone = lastSeekZoneId == skipCandidate.id && (now - lastSeekWallMs) < 1200L
            val isCooldownLoop = isSameRecentZone &&
                (curtainActive || (positionMs >= lastSeekTargetMs - 1500L && positionMs < skipCandidate.endMs))

            if (!isCooldownLoop) {
                if (settings.profile == AutoSkipProfile.CONVENIENCE &&
                    settings.convenienceBehavior == ConvenienceBehavior.PROMPT_BUTTON
                ) {
                    promptZone = skipCandidate
                    command = SkipCommand.ShowPrompt(skipCandidate)
                } else {
                    lastSeekZoneId = skipCandidate.id
                    lastSeekWallMs = now
                    lastSeekTargetMs = skipCandidate.endMs
                    curtainActive = true
                    command = buildSkipCommand(
                        zone = skipCandidate,
                        durationMs = durationMs,
                        allowUndo = settings.profile == AutoSkipProfile.CONVENIENCE
                    )
                    if (command is SkipCommand.SeekTo && command.showUndoBanner) {
                        pendingUndo = UndoSkipState(
                            zone = skipCandidate,
                            returnPositionMs = skipCandidate.startMs,
                            expiresAtWallMs = now + 3000L
                        )
                    }
                }
            }
        }

        val activeBlur = activeZones.firstOrNull {
            it.action == SkipAction.BLUR && it.contains(positionMs)
        }
        val activeMute = activeZones.firstOrNull {
            it.action == SkipAction.MUTE && it.contains(positionMs)
        }

        val shouldMute = activeMute != null ||
            (activeBlur != null && settings.blurAlsoMutesAudio) ||
            curtainActive

        val overlay = ZoneOverlayState(
            isZoneMuted = shouldMute,
            isZoneBlurred = activeBlur != null,
            isCurtainActive = curtainActive,
            activePromptZone = promptZone,
            pendingUndo = pendingUndo,
            activeZoneLabel = (activeBlur ?: activeMute ?: skipCandidate)?.label
        )

        return command to overlay
    }

    @Synchronized
    fun onSeekCompleted() {
        curtainActive = false
    }

    /**
     * Enforces:
     * 1. Rewind Guard: seeking backward into a SKIP zone jumps before startMs (prevents loop & accidental exposure).
     * 2. Strict Mode forward seek: seeking into a SKIP zone immediately jumps to endMs.
     * 3. Convenience Mode forward seek: temporarily bypasses that zone so user can inspect it.
     */
    @Synchronized
    fun onUserSeekRequested(
        fromPositionMs: Long,
        rawTargetMs: Long,
        durationMs: Long
    ): Long {
        if (!settings.enabled || activeZones.isEmpty()) {
            return if (durationMs > 0L) rawTargetMs.coerceIn(0L, durationMs) else rawTargetMs.coerceAtLeast(0L)
        }

        val clampedTarget = if (durationMs > 0L) {
            rawTargetMs.coerceIn(0L, durationMs)
        } else {
            rawTargetMs.coerceAtLeast(0L)
        }
        val isBackward = clampedTarget < fromPositionMs

        val hitZone = activeZones.firstOrNull {
            it.action == SkipAction.SKIP && it.contains(clampedTarget)
        } ?: return clampedTarget

        if (isBackward) {
            // Rewind Guard: jump cleanly before the start of this skip zone (and any contiguous preceding skip zones)
            var safeTarget = (hitZone.startMs - 5000L).coerceAtLeast(0L)
            while (true) {
                val overlappingPrev = activeZones.firstOrNull {
                    it.action == SkipAction.SKIP && it.contains(safeTarget)
                } ?: break
                if (overlappingPrev.startMs <= 0L) {
                    safeTarget = overlappingPrev.endMs
                    break
                }
                safeTarget = (overlappingPrev.startMs - 5000L).coerceAtLeast(0L)
            }
            return safeTarget
        }

        return if (settings.profile == AutoSkipProfile.STRICT) {
            if (durationMs > 0L && hitZone.endMs >= durationMs - 250L) {
                durationMs
            } else {
                hitZone.endMs
            }
        } else {
            // Convenience Smart Manual Seek Bypass
            bypassedZoneIds += hitZone.id
            clampedTarget
        }
    }

    @Synchronized
    fun confirmPromptSkip(zone: SkipZone, durationMs: Long): SkipCommand {
        val now = clockMs()
        lastSeekZoneId = zone.id
        lastSeekWallMs = now
        lastSeekTargetMs = zone.endMs
        curtainActive = true
        val command = buildSkipCommand(zone, durationMs, allowUndo = true)
        if (command is SkipCommand.SeekTo && command.showUndoBanner) {
            pendingUndo = UndoSkipState(
                zone = zone,
                returnPositionMs = zone.startMs,
                expiresAtWallMs = now + 3000L
            )
        }
        return command
    }

    @Synchronized
    fun undoLastSkip(): Long? {
        if (settings.profile == AutoSkipProfile.STRICT) return null
        val undo = pendingUndo ?: return null
        pendingUndo = null
        bypassedZoneIds += undo.zone.id
        return undo.returnPositionMs
    }

    @Synchronized
    fun clearSessionBypasses() {
        bypassedZoneIds.clear()
        pendingUndo = null
        curtainActive = false
        lastSeekZoneId = null
    }

    @Synchronized
    fun isPositionInSkipZone(positionMs: Long): Boolean =
        settings.enabled && activeZones.any { it.action == SkipAction.SKIP && it.contains(positionMs) }

    /**
     * Validates A-B Repeat point so users don't trap A or B inside a skipped inappropriate scene.
     */
    @Synchronized
    fun sanitizeAbRepeatPoint(pointMs: Long, isPointB: Boolean): Long {
        if (!settings.enabled) return pointMs
        val hit = activeZones.firstOrNull { it.action == SkipAction.SKIP && it.contains(pointMs) }
            ?: return pointMs
        return if (isPointB) hit.startMs.coerceAtLeast(0L) else hit.endMs
    }

    @Synchronized
    fun shouldSuppressSubtitle(subStartMs: Long, subEndMs: Long, subtitleDelayMs: Long): Boolean {
        if (!settings.enabled || activeZones.isEmpty()) return false
        val effectiveStart = subStartMs + subtitleDelayMs
        val effectiveEnd = subEndMs + subtitleDelayMs
        return activeZones.any { zone ->
            zone.id !in bypassedZoneIds &&
                effectiveEnd > zone.startMs &&
                effectiveStart < zone.endMs
        }
    }

    private fun buildSkipCommand(
        zone: SkipZone,
        durationMs: Long,
        allowUndo: Boolean
    ): SkipCommand {
        if (durationMs > 0L && zone.endMs >= durationMs - 250L) {
            return SkipCommand.CompletePlayback(
                zone = zone,
                showBlackoutCurtain = true
            )
        }
        return SkipCommand.SeekTo(
            zone = zone,
            targetMs = zone.endMs,
            showBlackoutCurtain = true,
            showUndoBanner = allowUndo
        )
    }
}
