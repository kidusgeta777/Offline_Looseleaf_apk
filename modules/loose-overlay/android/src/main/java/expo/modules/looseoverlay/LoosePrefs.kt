package expo.modules.looseoverlay

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Ideas saved on the phone, the on/off choice and the circle's position. Nothing leaves the device. */
object LoosePrefs {
  private const val NAME = "loose_prefs"

  private fun sp(c: Context): SharedPreferences =
    c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

  // ---- ideas (stored as a JSON array, newest first) ----
  fun ideasJson(c: Context): String {
    val raw = sp(c).getString("ideas", "[]") ?: "[]"
    return try {
      val fixed = fixCats(c, JSONArray(raw)).toString()
      if (fixed != raw) sp(c).edit().putString("ideas", fixed).commit()
      fixed
    } catch (e: Exception) { raw }
  }

  private fun readIdeas(c: Context): JSONArray =
    try { JSONArray(ideasJson(c)) } catch (e: Exception) { JSONArray() }

  /** Any idea with no category (old or imported) goes into the first category. */
  private fun fixCats(c: Context, arr: JSONArray): JSONArray {
    val cats = categories(c)
    for (i in 0 until arr.length()) {
      val o = arr.optJSONObject(i) ?: continue
      val cat = o.optString("cat", "")
      if (cat.isBlank()) o.put("cat", cats[0])
      else if (cats.none { it == cat }) saveCatsAdd(c, cat)
    }
    return arr
  }

  private fun saveCatsAdd(c: Context, name: String) {
    val l = categories(c).toMutableList()
    if (l.none { it == name }) { l.add(name); saveCats(c, l) }
  }

  @Synchronized
  fun addIdea(c: Context, text: String, cat: String = "") {
    val old = readIdeas(c)
    val now = System.currentTimeMillis()
    val out = JSONArray()
    out.put(
      JSONObject()
        .put("id", now.toString() + "-" + (Math.random() * 100000).toInt())
        .put("text", text)
        .put("ts", now)
        .put("cat", cat)
    )
    for (i in 0 until old.length()) out.put(old.getJSONObject(i))
    sp(c).edit().putString("ideas", out.toString()).commit()
  }

  @Synchronized
  fun deleteIdea(c: Context, id: String) {
    val old = readIdeas(c)
    val out = JSONArray()
    for (i in 0 until old.length()) {
      val o = old.getJSONObject(i)
      if (o.optString("id") != id) out.put(o)
    }
    sp(c).edit().putString("ideas", out.toString()).commit()
  }

  /** Replaces the whole list (used after Open / edit). Ignored if the text is not a JSON array. */
  @Synchronized
  fun setIdeasJson(c: Context, json: String) {
    val arr = try { fixCats(c, JSONArray(json)) } catch (e: Exception) { return }
    sp(c).edit().putString("ideas", arr.toString()).commit()
  }

  @Synchronized
  fun clearIdeas(c: Context) {
    sp(c).edit().putString("ideas", "[]").commit()
  }

  // ---- circle on/off and position ----
  fun enabled(c: Context): Boolean = sp(c).getBoolean("enabled", false)
  fun setEnabled(c: Context, on: Boolean) {
    sp(c).edit().putBoolean("enabled", on).apply()
  }

  fun posX(c: Context, def: Int): Int = sp(c).getInt("x", def)
  fun posY(c: Context, def: Int): Int = sp(c).getInt("y", def)
  fun savePos(c: Context, x: Int, y: Int) {
    sp(c).edit().putInt("x", x).putInt("y", y).apply()
  }

  // ---- categories ----
  fun categories(c: Context): List<String> {
    val arr = try { JSONArray(sp(c).getString("cats", "[]")) } catch (e: Exception) { JSONArray() }
    val out = ArrayList<String>()
    for (i in 0 until arr.length()) out.add(arr.getString(i))
    if (out.isEmpty()) out.add("General")
    return out
  }

  private fun saveCats(c: Context, l: List<String>) {
    sp(c).edit().putString("cats", JSONArray(l).toString()).commit()
  }

  fun currentCat(c: Context): String {
    val l = categories(c)
    val cur = sp(c).getString("cat", l[0]) ?: l[0]
    return if (cur in l) cur else l[0]
  }

  fun setCurrentCat(c: Context, name: String) {
    sp(c).edit().putString("cat", name).apply()
  }

  @Synchronized
  fun addCategory(c: Context, name: String) {
    val n = name.trim()
    if (n.isEmpty()) return
    val l = categories(c).toMutableList()
    if (l.none { it.equals(n, true) }) { l.add(n); saveCats(c, l) }
    setCurrentCat(c, l.first { it.equals(n, true) })
  }

  @Synchronized
  fun deleteCategory(c: Context, name: String) {
    val l = categories(c).toMutableList()
    if (l.size <= 1) return
    l.remove(name)
    saveCats(c, l)
    val arr = readIdeas(c)
    for (i in 0 until arr.length()) {
      val o = arr.optJSONObject(i) ?: continue
      if (o.optString("cat") == name) o.put("cat", l[0])
    }
    sp(c).edit().putString("ideas", arr.toString()).commit()
    if (currentCat(c) == name) setCurrentCat(c, l[0])
  }
}
