package dev.alicebridge.app

import dev.alicebridge.domain.SetupSession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiTransferTest {
    private val session = SetupSession(
        "s", "midi", "cucumber", "ssid", "test", "resolver",
        stationIdentity = "midi1",
        currentVersion = "factory-7",
        targetVersion = MidiTransfer.MIDI_VERSION,
        adbVerified = true,
        adbRoot = true,
    )
    private val initial = MidiTransfer("s", 80_000)
    private val full = MidiTransfer.MIDI_SIZE
    private val digest = MidiTransfer.MIDI_SHA256
    private val installed = session.copy(currentVersion = session.targetVersion)

    private fun report(sent: Long, check: Int = 1, cycle: Int = check, stopped: Boolean = false): JSONObject {
        val status = when {
            stopped -> "Передача прервана"
            sent == full -> "Файл передан"
            else -> "Передача файла"
        }
        val ota = JSONObject()
            .put("platform", "cucumber")
            .put("version", session.targetVersion)
            .put("cycle", cycle)
            .put("sent", sent)
            .put("size", full)
            .put("status", status)
        return JSONObject()
            .put("feedback_schema", 2)
            .put("status", "device")
            .put("server_boot", 12.5)
            .put("check_event_id", check)
            .put("check_event_time", 90 + check)
            .put("platform", "cucumber")
            .put("target", session.targetVersion)
            .put("version", session.currentVersion)
            .put("ota", ota)
    }

    private fun sent() = initial.observe(report(100), 99_000).observe(report(full), 100_000)

    @Test fun onlyAutomaticMidiSessionsStartTracking() {
        assertNotNull(MidiTransfer.start(session, 80_000, manual = false))
        assertNull(MidiTransfer.start(session.copy(platform = "other"), 80_000, manual = false))
        assertNull(MidiTransfer.start(session.copy(modelId = "other"), 80_000, manual = false))
        assertNull(MidiTransfer.start(session, 80_000, manual = true))
        assertTrue(AppSnapshot(session = session, running = true, directMode = true).profileAllowed)
        assertTrue(AppSnapshot(session = session, running = true).profileAllowed)
    }

    @Test fun progressContinuesAfterAdbAndKeepsTheLastCountOnInterruption() {
        val attempts = listOf(
            70_516_736L to "40,70%",
            69_992_448L to "40,40%",
            83_820_544L to "48,38%",
            81_657_856L to "47,13%",
            76_480_512L to "44,14%",
            105_906_176L to "61,12%",
        )
        val partial = initial.observe(report(48_758_784), 98_000).confirm(session)
        assertEquals("28,14%", partial.percentage)
        assertFalse(partial.confirm(session, digest).permits(session))
        for ((bytes, percent) in attempts) {
            val sending = partial.observe(report(bytes), 99_000)
            assertEquals(percent, sending.percentage)
            assertFalse(sending.permits(session))
            val failed = sending.observe(report(bytes, stopped = true), 100_000).confirm(session)
            assertEquals(MidiStage.INTERRUPTED, failed.stage)
            assertEquals(bytes, failed.sent)
            assertEquals(percent, failed.percentage)
            assertFalse(failed.permits(session))
        }
    }

    @Test fun profileNeedsAnActiveSessionAndLocalEvidence() {
        val snapshot = AppSnapshot(
            session = session.copy(transferredBytes = full, totalBytes = full),
            running = true,
            midiTransfer = initial,
        )
        assertFalse(snapshot.profileAllowed)
        val complete = sent()
        assertTrue(complete.canCheckFile)
        assertFalse(snapshot.copy(midiTransfer = complete).profileAllowed)
        assertFalse(complete.confirm(session, "bad").permits(session))
        val checked = complete.confirm(session, digest)
        assertEquals("100%", checked.percentage)
        val ready = snapshot.copy(midiTransfer = checked)
        assertTrue(ready.profileAllowed)
        assertFalse(ready.copy(running = false).profileAllowed)
        assertFalse(ready.copy(directMode = true).profileAllowed)
        assertFalse(ready.copy(session = null).profileAllowed)
    }

    @Test fun confirmationIsBoundToTheStationSessionAndFirmware() {
        val checked = sent().confirm(session, digest)
        assertTrue(checked.permits(session))
        assertFalse(checked.permits(session.copy(stationIdentity = "other")))
        assertFalse(checked.permits(session.copy(id = "other")))
        assertFalse(checked.permits(session.copy(adbRoot = false)))
        assertFalse(checked.permits(session.copy(adbVerified = false)))
        assertFalse(checked.permits(session.copy(targetVersion = "different")))
        assertFalse(checked.permits(session.copy(currentVersion = "different")))
    }

    @Test fun targetVersionCanBeConfirmedOnFirstAdbOrAfterRebootOnTheSameStation() {
        val complete = sent()
        val firstAdb = complete.confirm(installed)
        assertEquals(MidiStage.INSTALLED, firstAdb.stage)
        assertTrue(firstAdb.permits(installed))
        assertTrue(complete.confirm(session).confirm(installed).permits(installed))
        val bound = complete.confirm(session.copy(stationIdentity = "other"))
        assertFalse(bound.confirm(installed).permits(installed))
        assertFalse(initial.confirm(installed).permits(installed))
        val partial = initial.observe(report(1), 99_000)
        assertFalse(partial.confirm(installed).permits(installed))
        assertFalse(partial.confirm(session).confirm(installed).permits(installed))
    }

    @Test fun alreadyInstalledVersionNeedsAFreshCheckAndAdbButNoTransfer() {
        val data = report(0).put("version", session.targetVersion).apply { remove("ota") }
        val current = initial.observe(data, 99_000)
        assertFalse(current.permits(installed))
        assertFalse(current.confirm(session).permits(session))
        assertTrue(current.confirm(installed).permits(installed))
        val stale = initial.observe(data.put("check_event_time", 55), 99_000)
        assertFalse(stale.confirm(installed).permits(installed))
    }

    @Test fun currentBuildWithSuffixStillNeedsLiveAdbAndNoActiveTransfer() {
        val suffix = session.targetVersion + ".CONTROL:12345"
        val live = installed.copy(currentVersion = suffix)
        val data = report(1).put("version", suffix)
        assertFalse(initial.observe(data, 99_000).confirm(live).permits(live))
        data.remove("ota")
        val current = initial.observe(data, 99_000)
        assertTrue(current.confirm(live).permits(live))
        val different = live.copy(currentVersion = session.targetVersion.dropLast(1))
        assertFalse(current.confirm(different).permits(different))
    }

    @Test fun routeRecoveryAcceptsResumedRangeWithoutRestoringPermission() {
        val previous = sent().confirm(session, digest)
        val resumed = requireNotNull(MidiTransfer.start(session, 120_000, false, previous))
        assertFalse(resumed.permits(session))
        assertEquals(4096L, resumed.observe(report(4096), 121_000).sent)
        val fresh = requireNotNull(MidiTransfer.start(session, 120_000, false))
        assertEquals(0L, fresh.observe(report(4096), 121_000).sent)
        val other = requireNotNull(MidiTransfer.start(session.copy(id = "new"), 120_000, false, previous))
        assertEquals(0L, other.observe(report(4096), 121_000).sent)
    }

    @Test fun interruptionEvenAtFullSizeRequiresAnotherTransfer() {
        val failed = sent().observe(report(full, stopped = true), 101_000)
        assertEquals(MidiStage.INTERRUPTED, failed.stage)
        assertFalse(failed.confirm(session, digest).permits(session))
        val again = failed.observe(report(4096, check = 2), 102_000)
        assertEquals(4096L, again.sent)
        assertFalse(again.permits(session))
    }

    @Test fun temporaryOutageAfterSendingStillAllowsLocalVerification() {
        val offline = sent().offline()
        assertEquals(MidiStage.SENT, offline.stage)
        assertTrue(offline.canCheckFile)
        assertFalse(offline.permits(session))
        assertTrue(offline.confirm(session, digest).permits(session))
        assertFalse(initial.observe(report(1), 99_000).offline().confirm(session, digest).permits(session))
    }

    @Test fun rejectReplayedCountersForeignModelsManualFeedbackAndInvalidSizes() {
        val samples = listOf(
            report(full).put("check_event_time", 55),
            report(full).put("platform", "other"),
            report(full).put("manual", JSONObject()),
            report(full).put("status", "stale"),
            report(full).put("status", "ambiguous"),
            report(full, check = 2, cycle = 1),
            report(full + 1),
            report(-1),
            report(full).apply { getJSONObject("ota").put("size", 0) },
            report(full).apply { getJSONObject("ota").put("version", "other") },
            report(full).apply { getJSONObject("ota").put("platform", "other") },
            report(full).apply { getJSONObject("ota").put("status", "Передача файла") },
        )
        for (sample in samples) {
            val state = initial.observe(sample, 99_000).confirm(session, digest)
            assertFalse(sample.toString(), state.permits(session))
        }
        val newer = initial.observe(report(5, check = 2), 99_000)
        assertFalse(newer.observe(report(full, check = 1), 100_000).canCheckFile)
    }

    @Test fun newCycleRelocksAndDoesNotCarryOverOldProgress() {
        val verified = sent().confirm(session, digest)
        val next = verified.observe(report(full, check = 2, cycle = 1), 101_000)
        assertEquals(0L, next.sent)
        assertFalse(next.permits(session))
        assertFalse(verified.observe(report(1), 101_000).permits(session))
        assertFalse(verified.observe(report(1, check = 2), 101_000).permits(session))
    }

    @Test fun doNotRoundUpBeforeFinalByte() {
        assertEquals("99,99%", initial.observe(report(full - 1), 99_000).percentage)
    }
}
