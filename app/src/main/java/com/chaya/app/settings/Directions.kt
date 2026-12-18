package com.chaya.app.settings

/**
 * The way to a screen, as the app writes it for people. Each step is something they can tap: Home's Settings button,
 * then a row of Settings. Messages name a way only from here (DirectionsTest), after three of them sent people to
 * "Library › ⋮ › AI model", a menu the Library doesn't have.
 */
object Directions {
    /** Home's Settings button (HomeScreen), then the AI model row (SettingsScreen). */
    const val AI_MODEL = "Home › Settings › AI model"
}
