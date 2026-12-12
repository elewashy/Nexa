package com.elewashy.nexa.core.util

/** Escapes SQL `LIKE` wildcard characters using `!` as the escape character (`ESCAPE '!'`). */
fun String.escapeLikePattern(): String =
    replace("!", "!!").replace("%", "!%").replace("_", "!_")
