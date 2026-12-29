package dev.t4xsuite.contracts.appscope

import android.content.*
import android.content.pm.*
import dev.t4xsuite.proxy.*

class Prefs : SharedPreferences, SharedPreferences.Editor {
    val values = java.util.concurrent.ConcurrentHashMap<String, Any>()
    override fun getString(key: String, fallback: String?) = values[key] as? String ?: fallback
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, fallback: Set<String>?) = values[key] as? Set<String> ?: fallback
    override fun edit(): SharedPreferences.Editor = this
    override fun putString(key: String, value: String) = apply { values[key] = value }
    override fun putStringSet(key: String, value: Set<String>) = apply { values[key] = value }
    override fun apply() {}
}
class App : Context() {
    val prefs = Prefs()
    override val packageName = "dev.t4xsuite"
    override val packageManager = PackageManager(listOf(
        ApplicationInfo("user.z", 0, "Zebra"), ApplicationInfo("system.app", 1, "Aaron"),
        ApplicationInfo("org.mozilla.firefox", 0, "Firefox"), ApplicationInfo("com.android.chrome", 1, "Chrome"),
        ApplicationInfo("com.brave.browser", 0, "Brave"), ApplicationInfo("user.a", 0, "alpha"),
        ApplicationInfo("user.b", 0, "Beta"), ApplicationInfo(packageName, 0, "Our app"),
        ApplicationInfo("hidden.app", 0, "No launcher", false), ApplicationInfo("gone.app", 0, "Gone"),
        ApplicationInfo("no.icon", 0, "No icon")))
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        check(name == "t4x_vpn_scope" && mode == MODE_PRIVATE); return prefs
    }
}
fun create(app: App): AppScopeStore {
    val constructor = AppScopeStore::class.java.getDeclaredConstructor(Context::class.java)
    constructor.isAccessible = true
    return constructor.newInstance(app)
}
fun runTests() {
    val app = App()
    val store = create(app)
    check(store.captureMode == CaptureMode.IN_APP_BROWSER && store.selectedPackages.isEmpty())
    val input = mutableSetOf("user.a", "user.b", "", " ", app.packageName)
    store.selectedPackages = input; input.clear()
    check(store.selectedPackages == setOf("user.a", "user.b"))
    val snapshot = store.selectedPackages as MutableSet<String>; snapshot.clear()
    check(store.selectedPackages.size == 2)
    check(app.prefs.getStringSet("target_packages", null) == setOf("user.a", "user.b"))
    store.captureMode = CaptureMode.EXTERNAL_VPN
    val recreated = create(app)
    check(recreated.captureMode == CaptureMode.EXTERNAL_VPN && recreated.selectedPackages.size == 2)
    app.prefs.putString("capture_mode", "UNKNOWN_FUTURE_MODE")
    check(create(app).captureMode == CaptureMode.IN_APP_BROWSER)
    val apps = store.installedApps()
    check(apps.map { it.packageName } == listOf("com.brave.browser", "com.android.chrome", "org.mozilla.firefox",
        "user.a", "user.b", "no.icon", "user.z"))
    check(apps.first { it.packageName == "com.android.chrome" }.isSystem)
    check(apps.first { it.packageName == "no.icon" }.icon == null)
    check(store.installedApps(true).map { it.packageName } == listOf("com.brave.browser", "com.android.chrome",
        "org.mozilla.firefox", "system.app", "user.a", "user.b", "no.icon", "user.z"))
    check(AppScopeStore.KNOWN_BROWSERS.size == 6)
    val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
    val singleton = AppScopeStore.get(app)
    val threads = (0..7).map { n -> Thread {
        try {
            repeat(500) {
                check(AppScopeStore.get(app) === singleton)
                val set = setOf("thread.$n", "pair.$n")
                singleton.selectedPackages = set
                val read = singleton.selectedPackages
                check(read.size == 2 && read.map { it.substringAfter('.') }.distinct().size == 1)
                singleton.captureMode = if (n % 2 == 0) CaptureMode.IN_APP_BROWSER else CaptureMode.EXTERNAL_VPN
                check(singleton.captureMode in CaptureMode.entries)
            }
        } catch (failure: Throwable) { failures.add(failure) }
    } }
    threads.forEach { it.start() }; threads.forEach { it.join() }
    check(failures.isEmpty()) { failures.toString() }
    check(create(app).selectedPackages == singleton.selectedPackages)
    singleton.selectedPackages = emptySet()
    check(create(app).selectedPackages.isEmpty())
    println("PASS AppScopeStore: defaults, persistence, defensive copies, discovery/filter/order/races, 4000 concurrent writes")
}
