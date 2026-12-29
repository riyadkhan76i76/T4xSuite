package dev.t4xsuite.contracts.repeaterpad

// @production RepeaterPadTests_1

fun runTests() {
    var count = 0
    for (w in listOf(-1, 0, 1, 80, 240, 360, 640, 1280))
    for (h in listOf(-1, 0, 1, 79, 80, 144, 280, 720))
    for (pw in listOf(-1, 0, 240, 540, 1200))
    for (ph in listOf(-1, 0, 144, 280, 640))
    for (x in listOf(-1f, 0f, .5f, 1f, 2f, Float.NaN, Float.POSITIVE_INFINITY))
    for (y in listOf(-1f, 0f, .5f, 1f, 2f, Float.NaN, Float.NEGATIVE_INFINITY)) {
        val b = RepeaterPadMath.fit(w, h, pw, ph, x, y)
        val width = w.coerceAtLeast(0); val height = h.coerceAtLeast(0)
        check(b.x >= 0 && b.y >= 0 && b.width >= 0 && b.height >= 0)
        check(b.x + b.width <= width && b.y + b.height <= height)
        check(b.width == pw.coerceIn(0, width) && b.height == ph.coerceIn(0, height))
        count++
    }
    val bottom = RepeaterPadMath.fit(1000, 720, 540, 280, 1f, 1f)
    check(bottom.x == 460 && bottom.y == 440)
    val top = RepeaterPadMath.fit(1000, 720, 240, 144, 0f, 0f)
    check(top.x == 0 && top.y == 0)
    val resized = RepeaterPadMath.fit(1000, 720, 1200, 640, 1f, 1f)
    check(resized.width == 1000 && resized.height == 640 && resized.y == 80)
    val tiny = RepeaterPadMath.fit(240, 79, 540, 280, .5f, 1f)
    check(tiny.width == 240 && tiny.height == 79 && tiny.y == 0)
    var scaling = 0
    for (w in listOf(-1f, 0f, 120f, 240f, 360f, 540f, 1200f))
    for (h in listOf(-1f, 0f, 79f, 144f, 280f, 640f)) {
        val size = RepeaterPadMath.textSize(w, h)
        check(size in 9f..14f)
        check(RepeaterPadMath.textSize(w + 10, h) >= size)
        check(RepeaterPadMath.textSize(w, h + 10) >= size)
        scaling++
    }
    check(RepeaterPadMath.textSize(540f, 280f) == 14f)
    check(RepeaterPadMath.textSize(270f, 140f) == 9f)
    check(RepeaterPadMath.textSize(405f, 210f) == 10.5f)
    check(RepeaterPadMath.textSize(1200f, 640f) == 14f)
    println("PASS Repeater overlay: $count bounds + 4 exact cases; $scaling scaling cases + 4 exact sizes")
}
