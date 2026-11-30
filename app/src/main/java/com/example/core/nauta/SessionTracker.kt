package com.example.core.nauta

import android.os.SystemClock

enum class SessionOrigin {
  NONE,
  AUTHENTICATED_BY_APP,
  RECONSTRUCTED_FROM_PORTAL,
  CONNECTED_EXTERNAL_OR_UNVERIFIED,
  UNKNOWN_AFTER_RESTART,
}

data class SessionSnapshotSummary(
  val state: NautaSessionState,
  val remainingTime: RemainingTimeResult,
  val dataSession: DataSession,
  val capturedAtEpochMs: Long,
  val sourceLabel: String,
)

data class SessionTrackingSnapshot(
  val origin: SessionOrigin = SessionOrigin.NONE,
  val authenticatedSinceMonotonicMs: Long? = null,
  val remainingTime: RemainingTimeResult = RemainingTimeResult.Unavailable("No disponible"),
  val lastCheckEpochMs: Long? = null,
  val lastValidSnapshot: SessionSnapshotSummary? = null,
  val sessionNote: String = "Sin sesión iniciada en esta ejecución.",
) {
  fun computeElapsedSeconds(nowMonotonicMs: Long): Long? {
    val start = authenticatedSinceMonotonicMs ?: return null
    return ((nowMonotonicMs - start) / 1_000L).coerceAtLeast(0L)
  }
}

/**
 * Rastrea tiempo transcurrido mediante reloj monotónico durante la ejecución actual
 * y conserva únicamente el tiempo restante confirmado por el portal (o "No disponible").
 * Al reiniciar el proceso, no confía en un contador persistido.
 */
class SessionTracker(
  private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
  private val wallClockMs: () -> Long = { System.currentTimeMillis() },
) {
  private var snapshot = SessionTrackingSnapshot()

  fun current(): SessionTrackingSnapshot = snapshot

  fun markUnknownAfterRestart(hasSavedConfig: Boolean) {
    snapshot =
      SessionTrackingSnapshot(
        origin = if (hasSavedConfig) SessionOrigin.UNKNOWN_AFTER_RESTART else SessionOrigin.NONE,
        authenticatedSinceMonotonicMs = null,
        remainingTime = RemainingTimeResult.Unavailable("No disponible"),
        lastCheckEpochMs = null,
        lastValidSnapshot = null,
        sessionNote =
          if (hasSavedConfig) {
            "Proceso reiniciado: estado de sesión desconocido hasta comprobar red y portal."
          } else {
            "Sin sesión activa."
          },
      )
  }

  fun markConnectedByAppAuth(
    sessionInfo: NautaSessionInfo?,
    dataSession: DataSession?,
    sourceLabel: String = "Autenticación automática",
  ): SessionTrackingSnapshot {
    val nowMono = monotonicClockMs()
    val nowWall = wallClockMs()
    val effectiveRemaining =
      when (val rt = sessionInfo?.remainingTime) {
        is RemainingTimeResult.Confirmed -> rt
        else -> RemainingTimeResult.Unavailable("No disponible")
      }
    val validSnap =
      if (dataSession != null &&
        (sessionInfo?.state == NautaSessionState.ACTIVE_VERIFIED ||
          dataSession.capturedFields.containsKey("ATTRIBUTE_UUID") ||
          effectiveRemaining is RemainingTimeResult.Confirmed)
      ) {
        SessionSnapshotSummary(
          state = sessionInfo?.state ?: NautaSessionState.ACTIVE_VERIFIED,
          remainingTime = effectiveRemaining,
          dataSession = dataSession,
          capturedAtEpochMs = nowWall,
          sourceLabel = sourceLabel,
        )
      } else {
        snapshot.lastValidSnapshot
      }

    snapshot =
      snapshot.copy(
        origin = SessionOrigin.AUTHENTICATED_BY_APP,
        authenticatedSinceMonotonicMs = snapshot.authenticatedSinceMonotonicMs ?: nowMono,
        remainingTime = effectiveRemaining,
        lastCheckEpochMs = nowWall,
        lastValidSnapshot = validSnap,
        sessionNote = "Conectividad autenticada confirmada.",
      )
    return snapshot
  }

  fun markConnectedVerifiedFromInternetOrPortal(
    sessionInfo: NautaSessionInfo?,
    dataSession: DataSession?,
    sourceLabel: String = "Comprobación de conectividad",
  ): SessionTrackingSnapshot {
    val nowMono = monotonicClockMs()
    val nowWall = wallClockMs()
    val origin =
      if (sessionInfo?.state == NautaSessionState.ACTIVE_VERIFIED) {
        SessionOrigin.RECONSTRUCTED_FROM_PORTAL
      } else if (snapshot.origin == SessionOrigin.AUTHENTICATED_BY_APP) {
        SessionOrigin.AUTHENTICATED_BY_APP
      } else {
        SessionOrigin.CONNECTED_EXTERNAL_OR_UNVERIFIED
      }

    val remaining =
      when (val rt = sessionInfo?.remainingTime) {
        is RemainingTimeResult.Confirmed -> rt
        else -> snapshot.lastValidSnapshot?.remainingTime ?: RemainingTimeResult.Unavailable("No disponible")
      }

    val updatedValidSnap =
      if (dataSession != null &&
        sessionInfo != null &&
        (sessionInfo.state == NautaSessionState.ACTIVE_VERIFIED ||
          sessionInfo.remainingTime is RemainingTimeResult.Confirmed)
      ) {
        SessionSnapshotSummary(
          state = sessionInfo.state,
          remainingTime = sessionInfo.remainingTime,
          dataSession = dataSession,
          capturedAtEpochMs = nowWall,
          sourceLabel = sourceLabel,
        )
      } else {
        snapshot.lastValidSnapshot
      }

    snapshot =
      snapshot.copy(
        origin = origin,
        authenticatedSinceMonotonicMs = snapshot.authenticatedSinceMonotonicMs ?: nowMono,
        remainingTime = remaining,
        lastCheckEpochMs = nowWall,
        lastValidSnapshot = updatedValidSnap,
        sessionNote =
          if (origin == SessionOrigin.RECONSTRUCTED_FROM_PORTAL) {
            "Sesión activa confirmada por portal."
          } else {
            "Conectividad 204 confirmada; tiempo restante del portal no confirmado."
          },
      )
    return snapshot
  }

  fun recordCheckTimestampOnly(note: String? = null): SessionTrackingSnapshot {
    snapshot =
      snapshot.copy(
        lastCheckEpochMs = wallClockMs(),
        sessionNote = note ?: snapshot.sessionNote,
      )
    return snapshot
  }

  fun markDisconnectedOrExpired(
    clearValidSnapshot: Boolean,
    reason: String,
  ): SessionTrackingSnapshot {
    snapshot =
      snapshot.copy(
        origin = SessionOrigin.NONE,
        authenticatedSinceMonotonicMs = null,
        remainingTime = RemainingTimeResult.Unavailable("No disponible"),
        lastCheckEpochMs = wallClockMs(),
        lastValidSnapshot = if (clearValidSnapshot) null else snapshot.lastValidSnapshot,
        sessionNote = reason,
      )
    return snapshot
  }

  companion object {
    fun formatDuration(totalSeconds: Long): String {
      val clamped = totalSeconds.coerceAtLeast(0L)
      val hours = clamped / 3_600L
      val minutes = (clamped % 3_600L) / 60L
      val seconds = clamped % 60L
      return String.format(java.util.Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }
  }
}
