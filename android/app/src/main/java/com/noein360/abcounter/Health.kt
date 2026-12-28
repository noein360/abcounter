package com.noein360.abcounter

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import java.time.Instant
import java.time.ZoneId

/** ヘルスコネクト経由で、トレーニングの記録を Google Health に残す */
object Health {
    val PERMISSIONS = setOf(HealthPermission.getWritePermission(ExerciseSessionRecord::class))

    fun available(context: Context): Boolean =
        HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    suspend fun granted(context: Context): Boolean {
        if (!available(context)) return false
        val client = HealthConnectClient.getOrCreate(context)
        return client.permissionController.getGrantedPermissions().containsAll(PERMISSIONS)
    }

    /** 1回の運動（何セットか）を、筋トレのセッションとして書き込む */
    suspend fun recordSession(context: Context, startMs: Long, endMs: Long, reps: List<Int>, title: String = "腹筋ローラー"): Boolean {
        if (!granted(context)) return false
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(maxOf(endMs, startMs + 1000))
        val zone = ZoneId.systemDefault().rules
        val record = ExerciseSessionRecord(
            startTime = start,
            startZoneOffset = zone.getOffset(start),
            endTime = end,
            endZoneOffset = zone.getOffset(end),
            metadata = Metadata.activelyRecorded(Device(type = Device.TYPE_PHONE)),
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING,
            title = title,
            notes = "${reps.joinToString("・")}回（計${reps.sum()}回）",
        )
        HealthConnectClient.getOrCreate(context).insertRecords(listOf(record))
        return true
    }
}
