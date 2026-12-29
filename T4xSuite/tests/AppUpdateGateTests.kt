package dev.t4xsuite.contracts.appupdategate

// @production AppUpdateGateTests_1

fun runTests() {
    val week = AppUpdateGate.INTERVAL_MS
    check(week == 604_800_000L) { "7-day interval" }
    // First run: no stored timestamp.
    check(AppUpdateGate.isDue(1_000_000_000_000L, 0L))
    check(AppUpdateGate.isDue(1_000_000_000_000L, -1L))
    // Just checked.
    check(!AppUpdateGate.isDue(1_000_000_000_000L, 1_000_000_000_000L))
    // Under seven days.
    check(!AppUpdateGate.isDue(1_000_000_000_000L + week - 1, 1_000_000_000_000L))
    // Exactly seven days and beyond.
    check(AppUpdateGate.isDue(1_000_000_000_000L + week, 1_000_000_000_000L))
    check(AppUpdateGate.isDue(1_000_000_000_000L + week * 3, 1_000_000_000_000L))
    // Clock rollback: stored timestamp is in the future, so treat the check as due.
    check(AppUpdateGate.isDue(1_000_000_000_000L, 1_000_000_000_000L + 1))
    check(AppUpdateGate.isDue(0L, 1L))
    println("PASS app update gate: 9 seven-day/rollback checks")
}
