package io.github.u1010628593.tokenmonitor.data

import android.content.Context
import io.github.u1010628593.tokenmonitor.core.SnapshotJson
import io.github.u1010628593.tokenmonitor.core.StatsSnapshot
import java.io.File

object SnapshotFile {
    private const val NAME = "widget-snapshot.json"

    fun write(context: Context, snapshot: StatsSnapshot?) {
        val dir = context.filesDir
        val target = File(dir, NAME)
        if (snapshot == null) {
            target.delete()
            return
        }
        val temporary = File(dir, "$NAME.tmp")
        temporary.writeText(SnapshotJson.encode(snapshot))
        if (!temporary.renameTo(target)) {
            target.writeText(temporary.readText())
            temporary.delete()
        }
    }

    fun read(context: Context): StatsSnapshot? {
        val file = File(context.filesDir, NAME)
        if (!file.isFile) return null
        return SnapshotJson.decode(file.readText())
    }
}
