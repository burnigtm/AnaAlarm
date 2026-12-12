package com.anaalarm.data

/** The credential-protected alarm rows that alarm scheduling reconciles against. */
interface AlarmSource {
    suspend fun getAlarm(id: Long): AlarmEntity?
    suspend fun setAlarmEnabled(id: Long, enabled: Boolean)
    suspend fun getEnabledAlarms(): List<AlarmEntity>
}
