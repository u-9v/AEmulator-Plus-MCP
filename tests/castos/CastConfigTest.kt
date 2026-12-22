/* Added for AEmulator Plus (2026-12-15): test of CastConfigServer (JVM only):
 *   kotlinc app/src/main/java/app/aemu/core/CastConfigServer.kt tests/castos/CastConfigTest.kt -d out ; java -cp out:kotlin-stdlib.jar app.aemu.core.CastConfigTestKt
 * (reads the ROM tree from /home/claude/a/root: change the two paths) */
package app.aemu.core
import java.io.File
import java.net.*
fun main() {
    val root = File("/home/claude/a/root"); val logs = ArrayList<String>()
    // CastConfigServer looks under root/system/usr/share/eureka-apps/configs/apps.conf
    val tmp = File("/tmp/cfgroot"); tmp.deleteRecursively(); File(tmp, "system/usr/share/eureka-apps/configs").mkdirs()
    File("/home/claude/a/root/usr/share/eureka-apps/configs/apps.conf").copyTo(File(tmp, "system/usr/share/eureka-apps/configs/apps.conf"))
    val s = CastConfigServer(tmp) { logs.add(it); println("  log: $it") }
    check(s.start() && s.port > 0, "started")
    val c = URL("http://127.0.0.1:${s.port}/google-why-are-you-being-so-evilzz-whitelist?m=Chromecast&p=anchovy").openConnection() as HttpURLConnection
    val body = c.inputStream.readBytes()
    check(c.responseCode == 200 && String(body, 0, 7) == ")]}'\n{\"" && body.size == 45038 + 1, "whitelist served with a line feed after the guard (${body.size} bytes)")
    check(c.contentType.startsWith("application/json"), "content type")
    check(logs.any { it.contains("asked for /google-why-are-you-being-so-evilzz-whitelist?m=Chromecast") }, "request logged")
    // a data/eureka/apps.conf (the ROM's own updater) wins
    File(tmp, "data/eureka").mkdirs(); File(tmp, "data/eureka/apps.conf").writeText(")]}'{\"applications\":[]}")
    val b2 = URL("http://127.0.0.1:${s.port}/x").readBytes(); check(String(b2).contains("applications") && b2.size < 100, "downloaded apps.conf takes precedence")
    check(String(CastConfigServer.normalize(")]}' {\"a\":1}".toByteArray())) == ")]}'\n{\"a\":1}\n", "space after the guard -> line feed")
    check(String(CastConfigServer.normalize(")]}'\n{}\n".toByteArray())) == ")]}'\n{}\n", "a good one is left alone")
    check(String(CastConfigServer.normalize("{}".toByteArray())) == "{}\n", "no guard: only the final line feed")
    s.close()
    val empty = CastConfigServer(File("/tmp/none")) { println("  log: $it") }; check(!empty.start(), "no whitelist -> not started, says so")
    println("ALL OK")
}
fun check(c: Boolean, w: String) { if (!c) { System.err.println("FAIL $w"); System.exit(1) } else println("ok: $w") }
