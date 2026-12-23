package com.slalglel.citadelsweeperwear

import android.content.Context
import android.content.SharedPreferences

class WatchPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("citadel_watch_prefs", Context.MODE_PRIVATE)

    var difficulty: Difficulty
        get() = Difficulty.fromId(prefs.getString("difficulty", Difficulty.OUTPOST.id))
        set(value) = prefs.edit().putString("difficulty", value.id).apply()

    var mode: GameMode
        get() = GameMode.fromId(prefs.getString("mode", GameMode.PALADIN.id))
        set(value) = prefs.edit().putString("mode", value.id).apply()

    var soundEnabled: Boolean
        get() = prefs.getBoolean("sound", true)
        set(value) = prefs.edit().putBoolean("sound", value).apply()

    var hapticsEnabled: Boolean
        get() = prefs.getBoolean("haptics", true)
        set(value) = prefs.edit().putBoolean("haptics", value).apply()

    var currentStreak: Int
        get() = prefs.getInt("streak", 0)
        private set(value) = prefs.edit().putInt("streak", value).apply()

    var bestStreak: Int
        get() = prefs.getInt("best_streak", 0)
        private set(value) = prefs.edit().putInt("best_streak", value).apply()

    private fun bestKey(diff: Difficulty, mode: GameMode) = "best_${diff.id}_${mode.id}"
    private fun winKey(diff: Difficulty, mode: GameMode) = "win_${diff.id}_${mode.id}"
    private fun playKey(diff: Difficulty, mode: GameMode) = "play_${diff.id}_${mode.id}"

    fun getBestTime(diff: Difficulty, mode: GameMode): Int? {
        val v = prefs.getInt(bestKey(diff, mode), -1)
        return if (v >= 0) v else null
    }

    fun getWins(diff: Difficulty, mode: GameMode): Int = prefs.getInt(winKey(diff, mode), 0)
    fun getPlayed(diff: Difficulty, mode: GameMode): Int = prefs.getInt(playKey(diff, mode), 0)

    fun recordOutcome(diff: Difficulty, mode: GameMode, won: Boolean, seconds: Int): Boolean {
        val prevBest = getBestTime(diff, mode)
        val isNewBest = won && (prevBest == null || seconds < prevBest)
        val editor = prefs.edit()
        editor.putInt(playKey(diff, mode), getPlayed(diff, mode) + 1)
        if (won) {
            editor.putInt(winKey(diff, mode), getWins(diff, mode) + 1)
            val streak = currentStreak + 1
            editor.putInt("streak", streak)
            if (streak > bestStreak) editor.putInt("best_streak", streak)
            if (isNewBest) editor.putInt(bestKey(diff, mode), seconds)
        } else {
            editor.putInt("streak", 0)
        }
        editor.apply()
        return isNewBest
    }

    fun clearStats() {
        val editor = prefs.edit()
        for (d in Difficulty.entries) {
            for (m in GameMode.entries) {
                editor.remove(bestKey(d, m))
                editor.remove(winKey(d, m))
                editor.remove(playKey(d, m))
            }
        }
        editor.putInt("streak", 0)
        editor.putInt("best_streak", 0)
        editor.apply()
    }
}
