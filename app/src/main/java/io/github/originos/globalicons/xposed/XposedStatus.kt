package io.github.originos.globalicons.xposed

object XposedStatus {
    @JvmStatic
    fun isModuleActive(): Boolean = false

    @JvmStatic
    fun getXposedApiVersion(): Int = -1
}
