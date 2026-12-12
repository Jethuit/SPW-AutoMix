package automix

import androidx.sqlite.SQLiteConnection
import kotlinx.serialization.json.JsonObject

/** Runs in the same transaction as the user_version bump. No source audio is needed. */
internal fun migrateAnalysisBlocks(db: SQLiteConnection) {
    for (table in listOf("audio_features", "beat_analysis")) {
        db.execute("ALTER TABLE $table ADD COLUMN packed BLOB NOT NULL DEFAULT X''")
    }
    val sources = db.ids("audio_features")
    for (track in sources) {
        checkDspInterrupted()
        try {
            db.convertProfiles(track)
        } catch (_: java.io.UTFDataFormatException) {
            // Oversized legacy text is preserved by the JSON fallback below.
        } catch (_: IllegalArgumentException) {
            // The binary codec rejects out-of-range fields.
        }
    }
    for (table in listOf("audio_features", "beat_analysis")) {
        // Unknown fields and incomplete profiles retain their original JSON bytes for compatibility.
        db.execute("UPDATE $table SET packed=CAST(data AS BLOB) WHERE length(packed)=0")
        db.execute("ALTER TABLE $table DROP COLUMN data")
        db.execute("ALTER TABLE $table RENAME COLUMN packed TO data")
    }
    db.packPayloads("waveforms", AnalysisBlock.WAVE)
    db.packPayloads("mix_features", AnalysisBlock.MIX)
}

private fun SQLiteConnection.ids(table: String, condition: String = ""): List<Long> =
    prepare("SELECT rowid FROM $table $condition").use { rows ->
        buildList { while (rows.step()) add(rows.getLong(0)) }
    }

private fun SQLiteConnection.convertProfiles(track: Long) {
    val timings = mutableMapOf<Long, ByteArray>()
    var common: ByteArray? = null
    prepare("""
        SELECT a.data,b.data,b.id FROM audio_features a JOIN beat_analysis b ON a.track=b.track
        WHERE a.track=?
    """.trimIndent()).use { row ->
        row.bindLong(1, track)
        while (row.step()) {
            val audio = LegacyAnalysisJson.parse(row.getText(0)) ?: return
            val beats = LegacyAnalysisJson.parse(row.getText(1)) ?: return
            val original = JsonObject(audio + beats)
            val profile = LegacyAnalysisJson.readProfile(original) ?: return
            val encoded = AnalysisProfileCodec.audio(profile)
            val timing = AnalysisProfileCodec.beats(profile)
            val restored = AnalysisProfileCodec.decode(encoded, timing) ?: return
            if (LegacyAnalysisJson.restore(restored, null, "beat_scope" in beats, "analyzer" in beats) != original) return
            common = encoded
            timings[row.getLong(2)] = timing
        }
    }
    val audio = common ?: return
    prepare("UPDATE audio_features SET packed=? WHERE track=?").use {
        it.bindBlob(1, audio)
        it.bindLong(2, track)
        it.step()
    }
    prepare("UPDATE beat_analysis SET packed=? WHERE id=?").use {
        for ((id, timing) in timings) {
            it.bindBlob(1, timing)
            it.bindLong(2, id)
            it.step()
            it.reset()
        }
    }
}

private fun SQLiteConnection.packPayloads(table: String, codec: AnalysisBlock) {
    // Keep invalid payloads in place but exclude them from both decoding and subsequent reads.
    execute("UPDATE $table SET version=-1 WHERE length(data) > ${codec.maxBytes}")
    val ids = ids(table, "WHERE version!=-1")
    prepare("SELECT data FROM $table WHERE rowid=?").use { select ->
        prepare("UPDATE $table SET data=? WHERE rowid=?").use { update ->
            for (id in ids) {
                checkDspInterrupted()
                select.bindLong(1, id)
                check(select.step())
                val raw = select.getBlob(0)
                select.reset()
                val packed = codec.pack(raw)
                check(raw.contentEquals(codec.unpack(packed))) { "分析数据转换校验失败" }
                update.bindBlob(1, packed)
                update.bindLong(2, id)
                update.step()
                update.reset()
            }
        }
    }
}
