package com.akwondes.jarakmata

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("jarak", Context.MODE_PRIVATE)
    fun threshold(c: Context) = sp(c).getFloat("th", 25f)
    fun setThreshold(c: Context, v: Float) = sp(c).edit().putFloat("th", v).apply()
    fun calib(c: Context) = sp(c).getFloat("cal", 1f)
    fun setCalib(c: Context, v: Float) = sp(c).edit().putFloat("cal", v).apply()
    fun ipd(c: Context) = sp(c).getFloat("ipd", 63f)
    fun setIpd(c: Context, v: Float) = sp(c).edit().putFloat("ipd", v).apply()
    fun eco(c: Context) = sp(c).getBoolean("eco", true)
    fun setEco(c: Context, v: Boolean) = sp(c).edit().putBoolean("eco", v).apply()
}

/** Status bersama antara service dan UI. */
object Monitor {
    val running = MutableStateFlow(false)
    val distance = MutableStateFlow<Float?>(null) // cm, sudah dikalibrasi
    val raw = MutableStateFlow<Float?>(null)      // cm, belum dikalibrasi
}
