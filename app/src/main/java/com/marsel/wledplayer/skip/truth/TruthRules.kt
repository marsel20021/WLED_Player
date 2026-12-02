package com.marsel.wledplayer.skip.truth

/** Пороги сборки истины. Все значения — из разбора реальных расхождений источников. */
object TruthRules {

    /** Допуск при согласовании: абсолютный и относительный (доля от длительности серии). */
    const val TOL_START_MS = 5_000L
    const val TOL_END_MS = 8_000L
    const val TOL_START_RATIO = 0.02
    const val TOL_END_RATIO = 0.03

    /** Правдоподобность: заставка/пересказ не короче 5 с и не длиннее 5 мин. */
    const val MIN_INTRO_MS = 5_000L
    const val MAX_INTRO_MS = 5 * 60_000L
    const val MIN_CREDITS_MS = 20_000L

    /** Расхождение длины серии у источника с настоящей: больше 2% — запись от другой версии. */
    const val LENGTH_TOLERANCE = 0.02

    /** Ниже этой уверенности автоскип не включаем — только кнопка по требованию. */
    const val MIN_AUTO_CONFIDENCE = 0.6

    /** Сезонный профиль считаем по трём и более сериям, разброс границ — не больше 3 с. */
    const val PROFILE_MIN_EPISODES = 3
    const val PROFILE_MAX_MAD_MS = 3_000L

    /** Уверенность догадки: перенос по профилю. */
    const val GUESS_CONFIDENCE = 0.5
}
