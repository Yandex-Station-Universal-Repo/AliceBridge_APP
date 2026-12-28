package dev.alicebridge.app

import dev.alicebridge.domain.SetupSession
import org.json.JSONObject
import java.util.Locale

internal val SetupSession.isMidi: Boolean get() = modelId == "midi" && platform == "cucumber"

// update_for() can omit an OTA for the same build with a version suffix.
// Match only at a separator so a different numeric build (e.g. 16 vs 160) is never accepted.
private fun sameBuild(a: String, b: String): Boolean {
    if (a.isBlank() || b.isBlank()) return false
    if (a == b) return true
    val short = if (a.length < b.length) a else b
    val long = if (a.length < b.length) b else a
    val suffix = long.removePrefix(short)
    return long.startsWith(short) && suffix.length > 1 && suffix[0] in ".:-+" && suffix[1].isLetter()
}

enum class MidiStage { WAIT, SENDING, INTERRUPTED, OFFLINE, MANUAL, SENT, VERIFIED, INSTALLED }

/**
 * Session-local evidence. Never deserialize a permission to run setup from saved counters.
 * The server reports bytes written to a socket. Only the station can confirm receipt.
 */
data class MidiTransfer(
    val sessionId: String,
    val since: Long,
    val server: Double = 0.0,
    val cycle: Long = 0,
    val checkedAt: Long = 0,
    val source: String = "",
    val target: String = "",
    val sent: Long = 0,
    val size: Long = 0,
    val stage: MidiStage = MidiStage.WAIT,
    val device: String = "",
    val sourceDevice: String = "",
) {
    val interrupted get() = stage == MidiStage.INTERRUPTED
    val confirmed get() = stage == MidiStage.VERIFIED || stage == MidiStage.INSTALLED
    val percentage: String get() = when {
        size <= 0 -> "—"
        sent == size -> "100%"
        else -> String.format(Locale.forLanguageTag("ru"), "%.2f%%", (sent * 100.0 / size).coerceAtMost(99.99))
    }

    val title get() = when (stage) {
        MidiStage.WAIT -> "Ждём новую передачу"
        MidiStage.SENDING -> "Передача прошивки"
        MidiStage.INTERRUPTED -> "Передача прервана"
        MidiStage.OFFLINE -> "Нет свежего статуса передачи"
        MidiStage.MANUAL -> "Ручной режим без подтверждения"
        MidiStage.SENT -> "Сервер отправил файл"
        MidiStage.VERIFIED -> "Файл проверен на Миди"
        MidiStage.INSTALLED -> "Целевая версия на Миди"
    }
    val detail get() = when (stage) {
        MidiStage.WAIT -> "До подтверждения загрузки автоматическая настройка приостановлена."
        MidiStage.SENDING -> "Следим за передачей. Подключение ADB не запускает настройку."
        MidiStage.INTERRUPTED -> "Сохранён последний объём отправки. Скрипты ждут повторной загрузки."
        MidiStage.OFFLINE -> "Показаны последние данные сервера. Скрипты приостановлены."
        MidiStage.MANUAL -> "Сервер не сообщает достоверный прогресс ручного режима. Скрипты приостановлены."
        MidiStage.SENT -> "Ждём подтверждения на колонке по ADB. До этого скрипты не запустятся."
        MidiStage.VERIFIED -> "SHA-256 пакета совпал. Автонастройка разрешена. Установка прошивки не подтверждена."
        MidiStage.INSTALLED -> "Колонка сообщила целевую версию по ADB. Автонастройка разрешена."
    }

    fun permits(session: SetupSession): Boolean = confirmed &&
        session.isMidi &&
        session.id == sessionId &&
        session.adbVerified &&
        session.adbRoot &&
        device.isNotBlank() &&
        session.stationIdentity == device &&
        target == session.targetVersion &&
        (sameBuild(session.currentVersion, target) || (stage == MidiStage.VERIFIED && session.currentVersion == source))

    fun offline(): MidiTransfer = if (confirmed ||
        interrupted ||
        stage == MidiStage.SENT ||
        stage == MidiStage.MANUAL
    ) {
        this
    } else {
        copy(stage = MidiStage.OFFLINE)
    }

    fun observe(data: JSONObject, now: Long): MidiTransfer {
        if (sessionId.isBlank()) return this
        if (!data.isNull("manual")) return MidiTransfer(sessionId, since, stage = MidiStage.MANUAL)
        if (cycle == 0L && data.optString("status") in setOf("network_activity", "stale", "client_traffic")) {
            return copy(stage = MidiStage.WAIT)
        }
        if (data.optString("status") != "device" ||
            data.optInt("feedback_schema") < 2 ||
            data.optString("platform") != "cucumber"
        ) {
            return offline()
        }
        val boot = data.optDouble("server_boot", 0.0)
        val id = data.optLong("check_event_id")
        val time = (data.optDouble("check_event_time", 0.0) * 1000).toLong()
        if (cycle == 0L && time < since) return copy(stage = MidiStage.WAIT)
        if (!boot.isFinite() ||
            boot <= 0 ||
            id <= 0 ||
            time < since ||
            time > now + 30_000 ||
            time < checkedAt ||
            boot < server ||
            (server == boot && id < cycle)
        ) {
            return offline()
        }
        val from = data.optString("version").trim()
        val to = data.optString("target").trim()
        // A subsequent check may already be from the rebooted device. Verify through live ADB.
        if (target.isNotBlank() &&
            sameBuild(target, from) &&
            (stage == MidiStage.SENT || confirmed) &&
            (to == target || to.isBlank()) &&
            server == boot
        ) {
            return this
        }
        if (to.isBlank() || from.isBlank()) return offline()
        val same = boot == server && id == cycle && target == to && source == from
        val base = if (same) this else MidiTransfer(sessionId, since, boot, id, time, from, to)
        val ota = data.optJSONObject("ota")
        // A current device needs no new download. Still require its live version over ADB.
        if (sameBuild(from, to) && ota?.optLong("cycle") != id) {
            return if (base.stage == MidiStage.OFFLINE && base.size == 0L) base.copy(stage = MidiStage.WAIT) else base
        }
        if (ota == null) return if (same) offline() else base
        if (ota.optLong("cycle") != id ||
            ota.optString("platform") != "cucumber" ||
            ota.optString("version") != to
        ) {
            return if (same) offline() else base
        }
        val bytes = ota.optLong("sent", -1)
        val total = ota.optLong("size", 0)
        if (total <= 0 || bytes !in 0..total || total > 16L * 1024 * 1024 * 1024) return base.offline()
        val status = ota.optString("status").trim()
        val phase = when {
            status.startsWith("Передача прервана", true) -> MidiStage.INTERRUPTED
            bytes == total && status.startsWith("Файл передан", true) -> MidiStage.SENT
            bytes < total && status == "Передача файла" -> MidiStage.SENDING
            else -> MidiStage.OFFLINE
        }
        if (base.confirmed && phase == MidiStage.SENT && total == base.size) return base
        return base.copy(stage = phase, size = total, sent = bytes, device = "")
    }

    /** The digest is computed locally on the speaker, never supplied by the feedback server. */
    fun confirm(session: SetupSession, digest: String = ""): MidiTransfer {
        if (confirmed ||
            sessionId != session.id ||
            !session.isMidi ||
            !session.adbVerified ||
            session.stationIdentity.isBlank() ||
            cycle <= 0 ||
            target.isBlank() ||
            session.targetVersion != target
        ) {
            return this
        }
        val atTarget = sameBuild(session.currentVersion, target)
        val bound = if (sourceDevice.isBlank() && (session.currentVersion == source || atTarget)) {
            copy(sourceDevice = session.stationIdentity)
        } else {
            this
        }
        if (bound.sourceDevice != session.stationIdentity) return bound
        val alreadyCurrent = stage == MidiStage.WAIT && sameBuild(source, target)
        if (!alreadyCurrent && (stage != MidiStage.SENT || sent <= 0 || sent != size)) return bound
        val proof = when {
            atTarget -> MidiStage.INSTALLED
            canCheckFile && session.currentVersion == source && digest == MIDI_SHA256 -> MidiStage.VERIFIED
            else -> return bound
        }
        return bound.copy(stage = proof, device = session.stationIdentity)
    }

    val canCheckFile get() = stage == MidiStage.SENT && size == MIDI_SIZE && sent == size && target == MIDI_VERSION
    companion object {
        fun start(session: SetupSession, now: Long, manual: Boolean, recovering: MidiTransfer? = null): MidiTransfer? {
            if (!session.isMidi || manual) return null
            // Route recovery can resume a range request without a new check_updates.
            // Keep the original time boundary, never the permission to apply a profile.
            val since = recovering?.takeIf { it.sessionId == session.id }?.since ?: now
            return MidiTransfer(session.id, since)
        }

        // Only this catalog entry has a pinned digest. Other versions require live ADB version confirmation.
        const val MIDI_VERSION = "0.369.1.46.4778262955.20261013.160"
        const val MIDI_SIZE = 173266432L
        const val MIDI_SHA256 = "5b7858a7e18130d5ab962566713cbe30ce63f3d09973983fee2752fd960f7dbb"
    }
}
