package com.bydmate.app.voice

import android.annotation.SuppressLint
import android.content.SharedPreferences
import com.bydmate.app.voice.GigaAmModelManager.Integrity

/**
 * What a service start does with a tripped [AsrLoadGuard]: the files are checked against the
 * hashes taken when they were known good, and deleted only when that check says they are bad.
 *
 * Deleting on every trip cost DiLink 3 drivers the 226 MB model again and again (field log,
 * 2026-11): the Android 10 accessibility recovery force-stops the app seconds after every start,
 * while the start-up warm-up is still loading the model, so the guard kept counting kills that
 * had nothing to do with the files.
 */
class AsrGuardRecovery(
    private val guard: AsrLoadGuard,
    private val files: Files,
    private val journal: SharedPreferences,
    private val deleteIntactOnRepeat: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(guard: AsrLoadGuard, manager: GigaAmModelManager, journal: SharedPreferences) :
        this(guard, ManagerFiles(manager), journal)

    private class ManagerFiles(private val manager: GigaAmModelManager) : Files {
        override suspend fun verifyIntegrity() = manager.verifyIntegrity()
        override fun unverifiedKeptBefore() = manager.unverifiedKeptBefore()
        override suspend fun markUnverifiedKept() = manager.markUnverifiedKept()
        override suspend fun delete() {
            // Keep the shared VAD intact for other languages when only the recognition model failed.
            val vadIntact = manager.verifyVadIntegrity() == Integrity.INTACT
            manager.delete()
            if (!vadIntact) manager.deleteVad()
        }
    }

    private class VadOnlyFiles(private val manager: GigaAmModelManager) : Files {
        override suspend fun verifyIntegrity() = manager.verifyVadIntegrity()
        override fun unverifiedKeptBefore() = manager.vadUnverifiedKeptBefore()
        override suspend fun markUnverifiedKept() = manager.markVadUnverifiedKept()
        override suspend fun delete() = manager.deleteVad()
    }

    private class TtsFiles(private val manager: TtsModelManager, private val voice: TtsVoice) : Files {
        override suspend fun verifyIntegrity() = manager.verifyIntegrity(voice)
        override fun unverifiedKeptBefore() = manager.unverifiedKeptBefore(voice.modelDirId)
        override suspend fun markUnverifiedKept() = manager.markUnverifiedKept(voice.modelDirId)
        override suspend fun delete() = manager.delete(voice.modelDirId)
    }

    /** The part of a model manager this needs; an interface so the decision is unit-tested. */
    interface Files {
        suspend fun verifyIntegrity(): Integrity
        fun unverifiedKeptBefore(): Boolean
        suspend fun markUnverifiedKept()
        suspend fun delete()
    }

    enum class Outcome {
        NOT_TRIPPED,
        /** Files match their hashes: the interrupted loads were process kills, the model stays. */
        KEPT_INTACT,
        /** No hash to compare with yet: kept once, so a good model is not thrown away on a guess. */
        KEPT_UNVERIFIED,
        /** A file differs from its hash, is missing, or stayed unverifiable after a second trip; for
         *  the offline voice also intact files on a second trip without a successful load. */
        DELETED,
    }

    suspend fun run(): Outcome {
        if (!guard.isTripped()) return Outcome.NOT_TRIPPED
        val counts = guard.inheritedCounts()
        val integrity = runCatching { files.verifyIntegrity() }.getOrDefault(Integrity.UNVERIFIED)
        val outcome = decide(integrity, files.unverifiedKeptBefore(), deleteIntactOnRepeat)
        when (outcome) {
            Outcome.DELETED -> files.delete()
            Outcome.KEPT_UNVERIFIED, Outcome.KEPT_INTACT -> files.markUnverifiedKept()
            Outcome.NOT_TRIPPED -> Unit
        }
        guard.reset()
        record(outcome, integrity, counts)
        return outcome
    }

    @SuppressLint("ApplySharedPref")
    private fun record(outcome: Outcome, integrity: Integrity, counts: Map<String, Int>) {
        journal.edit()
            .putLong(KEY_LAST_AT, now())
            .putString(KEY_LAST, "${outcome.name.lowercase()} integrity=${integrity.name.lowercase()} " +
                "recognizer=${counts[AsrLoadGuard.ARTIFACT_RECOGNIZER] ?: 0} vad=${counts[AsrLoadGuard.ARTIFACT_VAD] ?: 0}" +
                (counts[AsrLoadGuard.ARTIFACT_TTS]?.takeIf { it > 0 }?.let { " tts=$it" } ?: ""))
            .putInt(KEY_COUNT_PREFIX + outcome.name, journal.getInt(KEY_COUNT_PREFIX + outcome.name, 0) + 1)
            .commit()
    }

    companion object {
        const val PREFS_NAME = "asr_guard_recovery"
        const val TTS_PREFS_NAME = "tts_guard_recovery"
        const val KEY_LAST_AT = "last_at"
        const val KEY_LAST = "last"
        const val KEY_COUNT_PREFIX = "count_"

        /** Recovery for online voice languages that load only the shared silero VAD. */
        fun vadOnly(
            guard: AsrLoadGuard,
            manager: GigaAmModelManager,
            journal: SharedPreferences,
        ): AsrGuardRecovery = AsrGuardRecovery(guard, VadOnlyFiles(manager), journal)

        /** Recovery for the offline voice, with its own guard and journal. Good files are kept once:
         *  a second trip without one successful load in between means this car cannot run the voice,
         *  and every voice press would crash the app again. */
        fun tts(
            guard: AsrLoadGuard,
            manager: TtsModelManager,
            voice: TtsVoice,
            journal: SharedPreferences,
        ): AsrGuardRecovery =
            AsrGuardRecovery(guard, TtsFiles(manager, voice), journal, deleteIntactOnRepeat = true)

        fun decide(
            integrity: Integrity,
            keptBefore: Boolean,
            deleteIntactOnRepeat: Boolean = false,
        ): Outcome = when (integrity) {
            Integrity.INTACT ->
                if (keptBefore && deleteIntactOnRepeat) Outcome.DELETED else Outcome.KEPT_INTACT
            Integrity.CORRUPT -> Outcome.DELETED
            Integrity.UNVERIFIED -> if (keptBefore) Outcome.DELETED else Outcome.KEPT_UNVERIFIED
        }

        /**
         * Whether the service preloads the model at start. Not after a delete, and not while a
         * kept trip is unsettled ([keptMark]: no process has loaded both the recognizer and the
         * VAD since): files that abort the native load every time would otherwise crash the app
         * at every start. The model then loads on the first voice press.
         */
        fun warmUpAtStart(outcome: Outcome, keptMark: Boolean): Boolean =
            outcome != Outcome.DELETED && !keptMark

        /** One dump line: what the last trip did and how often each outcome happened. */
        fun dumpLine(journal: SharedPreferences): String {
            val counts = Outcome.entries.filter { it != Outcome.NOT_TRIPPED }
                .joinToString(" ") { "${it.name.lowercase()}=${journal.getInt(KEY_COUNT_PREFIX + it.name, 0)}" }
            val at = journal.getLong(KEY_LAST_AT, 0L)
            val last = journal.getString(KEY_LAST, null)
            return "guard_recovery: $counts last=${last ?: "-"}" +
                if (at > 0L) " at=${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))}" else ""
        }
    }
}
