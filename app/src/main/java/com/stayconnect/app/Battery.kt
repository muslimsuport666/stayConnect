package com.stayconnect.app

import android.content.Context
import android.os.BatteryManager

/** Заряд телефона: нужен, чтобы тяжёлые фоновые задачи не запускались на низком заряде. */
object Battery {
    /** Заряжается ли телефон. */
    fun isCharging(context: Context): Boolean {
        val bm = context.applicationContext.getSystemService(BatteryManager::class.java) ?: return false
        return runCatching { bm.isCharging }.getOrDefault(false)
    }

    /** Уровень заряда, проценты. */
    fun level(context: Context): Int {
        val bm = context.applicationContext.getSystemService(BatteryManager::class.java) ?: return 100
        val v = runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrDefault(100)
        return v.coerceIn(0, 100)
    }

    /**
     * Экономный режим при низком заряде: тяжёлое лучше не запускать.
     * [minLevel] — порог заряда, ниже которого задача пропускается:
     * 30% для обхода сети и замеров, 10% для синхронизации.
     */
    fun shouldSkipHeavy(context: Context, minLevel: Int = 30): Boolean {
        if (!Graph.settings.batterySaver) return false
        return !isCharging(context) && level(context) < minLevel
    }
}
