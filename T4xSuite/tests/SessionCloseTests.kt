package dev.t4xsuite.contracts.sessionclose

class Call { var cancels = 0; fun cancel() { cancels++ } }
class Capture { var releases = 0; fun release() { releases++ } }
class Views(val capture: Capture = Capture())
class RepeaterTab(val id: Int) { var raw = ""; var call: Call? = null; var views: Views? = null; var metrics: Any? = null; var showMetrics = false }
class State { val tabs = mutableListOf<RepeaterTab>(); var selected = 0 }
class AlertDialog {
    class Builder(val owner: Owner) {
        fun setTitle(title: String) = this
        fun setMessage(message: String) = this
        fun setNegativeButton(label: String, callback: Any?) = this
        fun setPositiveButton(label: String, callback: (Any?, Int) -> Unit) = this
        fun show() { owner.prompts++ }
    }
}
class Owner {
    val workbench = State(); var saves = 0; var binds = 0; var prompts = 0
    fun saveRepeaterDraft() { saves++ }
    fun bindRepeaterTab() { binds++ }

// @production SessionCloseTests_1

}
fun runTests() {
    var cases = 0
    for (count in 2..8) for (selected in 0 until count) for (removed in 0 until count) {
        val owner = Owner()
        val tabs = (1..count).map { RepeaterTab(it) }; owner.workbench.tabs.addAll(tabs)
        owner.workbench.selected = tabs[selected].id
        val target = tabs[removed]; target.raw = "sensitive draft"; target.views = Views()
        val capture = target.views!!.capture
        val call = Call(); target.call = call
        owner.closeRepeaterTab(target, confirmDiscard = false)
        val adjacent = if (removed + 1 < count) tabs[removed + 1].id else tabs[removed - 1].id
        check(owner.workbench.selected == if (selected == removed) adjacent else tabs[selected].id)
        check(owner.workbench.tabs == tabs.filter { it !== target })
        check(call.cancels == 1 && target.call == null && target.views == null)
        check(capture.releases == 1)
        check(owner.saves == 1 && owner.binds == 1 && owner.prompts == 0)
        cases++
    }
    val owner = Owner(); val one = RepeaterTab(1); val two = RepeaterTab(2)
    owner.workbench.tabs.addAll(listOf(one, two)); owner.workbench.selected = 1
    two.raw = "draft"; owner.closeRepeaterTab(two) // Tools keeps existing confirmation.
    check(owner.prompts == 1 && owner.workbench.tabs.size == 2 && owner.binds == 0)
    owner.closeRepeaterTab(two, false)
    owner.closeRepeaterTab(one, false) // Last session cannot be removed.
    check(owner.workbench.tabs == listOf(one) && owner.workbench.selected == 1)
    check(owner.saves == 1 && owner.binds == 1)
    val stale = RepeaterTab(99); owner.workbench.tabs.add(two)
    owner.closeRepeaterTab(stale, false)
    check(owner.saves == 1 && owner.binds == 1)
    println("PASS visible session close: $cases selection/cancel cases + confirmation/last/stale guards")
}
