package android.content
open class Context { fun getString(i: Int): String = ""; val resources: Res = Res(); class Res { val configuration = Conf(); class Conf { val locales = listOf(java.util.Locale.ROOT) } } }
