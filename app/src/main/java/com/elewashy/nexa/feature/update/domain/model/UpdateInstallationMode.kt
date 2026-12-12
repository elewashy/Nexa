package com.elewashy.nexa.feature.update.domain.model

/** Which GitHub release channel and APK identity the updater should use. */
enum class UpdateInstallationMode(val storedValue: Int) {
    MainApp(0),
    SeparateApp(1),
    ;

    companion object {
        fun fromStoredValue(value: Int): UpdateInstallationMode =
            entries.firstOrNull { it.storedValue == value } ?: MainApp
    }
}
