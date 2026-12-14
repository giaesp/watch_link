package dev.watchlink.watch_link

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Stores the V3 health blocks the watch sends, one file per day and type:
 *   files/health/2026-12-14/7003.json
 * The watch resends the whole day at every sync, so a newer block replaces the older one.
 * Workouts (7004) are one file each, keyed by start time.
 *
 * Types: 7001 SpO2 · 7002 stress · 7003 heart rate · 7004 workout · 7005 GPS · 7006 swim ·
 * 7008 steps/activity · 7009 sleep · 7010 breathing training · 7011 noise · 7012 temperature ·
 * 7013 blood pressure · 7014 respiratory rate · 7015 body energy · 7016 HRV
 */
object HealthStore {
    private fun root(c: Context) = File(c.filesDir, "health")

    /** Returns the day ("yyyy-MM-dd") the block was saved under, or null if it was empty. */
    fun save(c: Context, type: Int, json: String): String? {
        val o = try { JSONObject(json) } catch (_: Throwable) { return null }
        val (y, m, d) = when (type) {
            7009 -> Triple(o.optInt("get_up_year"), o.optInt("get_up_month"), o.optInt("get_up_day"))
            else -> Triple(o.optInt("year"), o.optInt("month"), o.optInt("day"))
        }
        if (y == 0 || m == 0 || d == 0) return null          // empty block (no data of this type)
        val day = "%04d-%02d-%02d".format(y, m, d)
        val dir = File(root(c), day).apply { mkdirs() }
        val name = if (type == 7004)
            "7004_%02d%02d%02d.json".format(o.optInt("hour"), o.optInt("minute"), o.optInt("second"))
        else "$type.json"
        File(dir, name).writeText(json)
        return day
    }

    fun days(c: Context): List<String> =
        root(c).listFiles()?.filter { it.isDirectory }?.map { it.name }?.sortedDescending().orEmpty()

    /** All blocks of one day: file name (without .json) -> raw JSON. */
    fun day(c: Context, day: String): Map<String, String> =
        File(root(c), day).listFiles()?.filter { it.name.endsWith(".json") }
            ?.associate { it.name.removeSuffix(".json") to it.readText() }.orEmpty()
}
