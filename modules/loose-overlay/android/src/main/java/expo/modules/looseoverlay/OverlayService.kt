package expo.modules.looseoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.FrameLayout
import android.widget.Toast

/**
 * The floating circle. Draws over other apps with a draggable circle; tapping it opens a one-box
 * text field (Enter = new line, the box grows) with a send button that saves the text on the
 * phone (offline).
 */
class OverlayService : Service() {

  companion object {
    const val ACTION_STOP = "expo.modules.looseoverlay.STOP"
    private const val CHANNEL = "loose_overlay"
    private const val NOTIF_ID = 4107

    // ---- auto-collapse settings (change these to taste) ----
    private const val COLLAPSE_AFTER_SEND = true      // close the box right after saving
    private const val COLLAPSE_ON_OUTSIDE_TAP = true  // close when you tap anywhere outside the box
    private const val COLLAPSE_AFTER_IDLE_MS = 15000L // close after this long with no typing/touching (0 = never)

    @Volatile
    var running = false
  }

  private lateinit var wm: WindowManager
  private val main = Handler(Looper.getMainLooper())
  private var dp = 1f

  private var bubble: FrameLayout? = null
  private var bubbleLp: WindowManager.LayoutParams? = null
  private var bubbleIcon: IconView? = null

  private var panel: PanelLayout? = null
  private var panelLp: WindowManager.LayoutParams? = null
  private var input: EditText? = null
  private var sendBtn: FrameLayout? = null
  private var menuBox: LinearLayout? = null
  private var catBtn: FrameLayout? = null

  private var open = false
  private var draft = ""
  private var restoreY = -1
  private var bubbleDownAt = 0L

  /** True while the Cut/Copy/Paste/Select all menu (or its handles) is showing. */
  private var editMenuActive = false

  private val idleClose = Runnable { if (editMenuActive) bumpIdle() else closePanel() }

  /** Restart the idle countdown; called on typing, touching the box and opening it. */
  private fun bumpIdle() {
    main.removeCallbacks(idleClose)
    if (open && COLLAPSE_AFTER_IDLE_MS > 0) main.postDelayed(idleClose, COLLAPSE_AFTER_IDLE_MS)
  }

  /** A touch landed outside the box. Ignore it if it was the circle itself (that toggles on its own). */
  private fun onOutsideTouch() {
    if (!COLLAPSE_ON_OUTSIDE_TAP) return
    main.postDelayed({
      if (editMenuActive || input?.hasSelection() == true) return@postDelayed
      if (open && SystemClock.uptimeMillis() - bubbleDownAt > 400) closePanel()
    }, 60)
  }

  private fun px(v: Int): Int = (v * dp + 0.5f).toInt()

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    dp = resources.displayMetrics.density
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      LoosePrefs.setEnabled(this, false)
      stopSelf()
      return START_NOT_STICKY
    }
    // A foreground service must always call startForeground right after being started.
    startFg()
    if (!LoosePrefs.enabled(this) || !Settings.canDrawOverlays(this)) {
      stopSelf()
      return START_NOT_STICKY
    }
    if (bubble == null) addBubble()
    running = true
    return START_STICKY
  }

  override fun onDestroy() {
    running = false
    closePanel()
    bubble?.let { runCatching { wm.removeView(it) } }
    bubble = null
    super.onDestroy()
  }

  // ------------------------------------------------------------ notification --
  @Suppress("DEPRECATION")
  private fun startFg() {
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= 26) {
      nm.createNotificationChannel(
        NotificationChannel(CHANNEL, "Floating circle", NotificationManager.IMPORTANCE_LOW)
      )
    }
    val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val stopPi = PendingIntent.getService(
      this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), piFlags
    )
    val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
    b.setContentTitle("Loose is on")
      .setContentText("The floating circle is showing")
      .setSmallIcon(android.R.drawable.ic_menu_edit)
      .setOngoing(true)
    packageManager.getLaunchIntentForPackage(packageName)?.let {
      b.setContentIntent(PendingIntent.getActivity(this, 0, it, piFlags))
    }
    b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Turn off", stopPi)
    val n = b.build()
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    } else {
      startForeground(NOTIF_ID, n)
    }
  }

  // ------------------------------------------------------------------ drawing --
  @Suppress("DEPRECATION")
  private fun overlayType(): Int {
    return if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    else WindowManager.LayoutParams.TYPE_PHONE
  }

  private fun roundBg(fill: Int, radiusPx: Int, stroke: Int, oval: Boolean = false): GradientDrawable {
    val g = GradientDrawable()
    g.shape = if (oval) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
    if (!oval) g.cornerRadius = radiusPx.toFloat()
    g.setColor(fill)
    g.setStroke(px(1), stroke)
    return g
  }

  private val panelFill get() = Color.argb(215, 26, 18, 64)
  private val outline get() = Color.argb(110, 255, 255, 255)

  private fun addBubble() {
    val dm = resources.displayMetrics
    val size = px(44)
    val frame = FrameLayout(this)
    frame.background = roundBg(Color.argb(205, 42, 31, 94), 0, outline, oval = true)
    val icon = IconView(this, IconView.PLUS)
    frame.addView(icon, FrameLayout.LayoutParams(px(18), px(18), Gravity.CENTER))

    val lp = WindowManager.LayoutParams(
      size, size, overlayType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
      PixelFormat.TRANSLUCENT
    )
    lp.gravity = Gravity.TOP or Gravity.START
    lp.x = LoosePrefs.posX(this, dm.widthPixels - size - px(16))
    lp.y = LoosePrefs.posY(this, dm.heightPixels / 2)
    clampInto(lp)

    frame.setOnTouchListener(object : View.OnTouchListener {
      var sx = 0f
      var sy = 0f
      var ox = 0
      var oy = 0
      var moved = false
      override fun onTouch(v: View, e: MotionEvent): Boolean {
        when (e.action) {
          MotionEvent.ACTION_DOWN -> {
            sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false
            bubbleDownAt = SystemClock.uptimeMillis()
            return true
          }
          MotionEvent.ACTION_MOVE -> {
            val dx = e.rawX - sx
            val dy = e.rawY - sy
            if (!moved && Math.abs(dx) + Math.abs(dy) > px(6)) moved = true
            if (moved) {
              lp.x = ox + dx.toInt()
              lp.y = oy + dy.toInt()
              clampInto(lp)
              wm.updateViewLayout(frame, lp)
              if (open) layoutPanel()
            }
            return true
          }
          MotionEvent.ACTION_UP -> {
            if (!moved) togglePanel()
            else {
              if (open) restoreY = lp.y
              LoosePrefs.savePos(this@OverlayService, lp.x, lp.y)
            }
            return true
          }
        }
        return false
      }
    })

    wm.addView(frame, lp)
    bubble = frame
    bubbleLp = lp
    bubbleIcon = icon
  }

  /** Keep the circle on screen; while the field is open keep it high enough for the keyboard. */
  private fun clampInto(lp: WindowManager.LayoutParams) {
    val dm = resources.displayMetrics
    val size = px(44)
    val maxY = if (open) (dm.heightPixels * 0.40f).toInt() else dm.heightPixels - size
    lp.x = lp.x.coerceIn(0, dm.widthPixels - size)
    lp.y = lp.y.coerceIn(0, maxY.coerceAtLeast(0))
  }

  // -------------------------------------------------------------------- panel --
  private fun togglePanel() {
    if (open) closePanel() else openPanel()
  }

  private fun openPanel() {
    val blp = bubbleLp ?: return
    val bub = bubble ?: return
    if (open) return
    restoreY = blp.y
    open = true
    // Lift the circle (and with it the field) so the keyboard does not cover them.
    clampInto(blp)
    wm.updateViewLayout(bub, blp)

    val root = PanelLayout(this, { closePanel() }, { onOutsideTouch() }, { bumpIdle() })
    root.orientation = LinearLayout.VERTICAL
    root.minimumHeight = px(44)
    root.background = roundBg(panelFill, px(22), outline)
    val row = FrameLayout(this)

    val et = EditText(this)
    et.background = null
    et.setTextColor(Color.WHITE)
    et.setHintTextColor(Color.argb(180, 255, 255, 255))
    et.hint = "Idea → " + LoosePrefs.currentCat(this)
    et.textSize = 16f
    et.minHeight = px(44)
    et.maxLines = 8
    et.gravity = Gravity.CENTER_VERTICAL
    et.setPadding(px(44), px(8), px(52), px(8))
    et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
      InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    et.setText(draft)
    et.setSelection(et.text.length)
    // Default Cut / Copy / Paste / Select all menu. The menu floats outside this window,
    // so remember when it is open to stop the outside-tap and idle auto-collapse.
    val menuCb = object : ActionMode.Callback {
      override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean { editMenuActive = true; return true }
      override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
      override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
      override fun onDestroyActionMode(mode: ActionMode?) { editMenuActive = false; bumpIdle() }
    }
    et.customSelectionActionModeCallback = menuCb
    if (android.os.Build.VERSION.SDK_INT >= 23) et.customInsertionActionModeCallback = menuCb
    et.isLongClickable = true
    et.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
      override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { bumpIdle() }
      override fun afterTextChanged(s: Editable?) {}
    })
    row.addView(et, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))

    val sendView = FrameLayout(this)
    sendView.background = roundBg(Color.argb(70, 255, 255, 255), 0, Color.argb(110, 255, 255, 255), oval = true)
    sendView.addView(IconView(this, IconView.SEND), FrameLayout.LayoutParams(px(16), px(16), Gravity.CENTER))
    val slp = FrameLayout.LayoutParams(px(32), px(32), Gravity.BOTTOM or Gravity.END)
    slp.setMargins(0, 0, px(6), px(6))
    sendView.setOnClickListener { send() }
    row.addView(sendView, slp)

    val catView = FrameLayout(this)
    catView.background = roundBg(Color.argb(70, 255, 255, 255), 0, Color.argb(110, 255, 255, 255), oval = true)
    catView.addView(IconView(this, IconView.TAG), FrameLayout.LayoutParams(px(16), px(16), Gravity.CENTER))
    val clp = FrameLayout.LayoutParams(px(32), px(32), Gravity.BOTTOM or Gravity.START)
    clp.setMargins(px(6), 0, 0, px(6))
    catView.setOnClickListener { toggleMenu(); bumpIdle() }
    row.addView(catView, clp)
    catBtn = catView

    root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    val mb = LinearLayout(this)
    mb.orientation = LinearLayout.VERTICAL
    mb.visibility = View.GONE
    root.addView(mb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    menuBox = mb

    val lp = WindowManager.LayoutParams(
      px(200), WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
      PixelFormat.TRANSLUCENT
    )
    lp.gravity = Gravity.TOP or Gravity.START
    lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
      WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE

    panel = root
    panelLp = lp
    input = et
    sendBtn = sendView
    layoutPanel()
    wm.addView(root, lp)
    bubbleIcon?.animate()?.rotation(45f)?.setDuration(180)?.start()

    bumpIdle()
    et.requestFocus()
    main.postDelayed({
      val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
      input?.let { imm.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT) }
    }, 200)
  }

  /** Same row as the circle, on whichever side has more room; one-line height = circle height. */
  private fun layoutPanel() {
    val lp = panelLp ?: return
    val blp = bubbleLp ?: return
    val dm = resources.displayMetrics
    val size = px(44)
    val gap = px(8)
    val m = px(12)
    val x: Int
    var w: Int
    if (blp.x + size / 2 < dm.widthPixels / 2) {
      x = blp.x + size + gap
      w = dm.widthPixels - x - m
    } else {
      w = blp.x - gap - m
      x = m
    }
    if (w < px(160)) w = px(160)
    lp.x = x
    lp.width = w
    lp.y = blp.y
    panel?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, lp) }
  }

  private fun closePanel() {
    editMenuActive = false
    val p = panel ?: return
    main.removeCallbacks(idleClose)
    draft = input?.text?.toString() ?: ""
    runCatching {
      val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
      imm.hideSoftInputFromWindow(p.windowToken, 0)
    }
    runCatching { wm.removeView(p) }
    panel = null
    panelLp = null
    input = null
    sendBtn = null
    menuBox = null
    catBtn = null
    open = false
    bubbleIcon?.animate()?.rotation(0f)?.setDuration(180)?.start()
    val blp = bubbleLp
    val bub = bubble
    if (blp != null && bub != null && restoreY >= 0) {
      blp.y = restoreY
      clampInto(blp)
      runCatching { wm.updateViewLayout(bub, blp) }
    }
    restoreY = -1
  }

  // ----------------------------------------------------------------- categories --
  private fun toggleMenu() {
    val mb = menuBox ?: return
    if (mb.visibility == View.VISIBLE) { mb.visibility = View.GONE; return }
    buildMenu()
    mb.visibility = View.VISIBLE
  }

  private fun rebuildKeepOpen() {
    buildMenu()
    input?.hint = "Idea → " + LoosePrefs.currentCat(this)
  }

  private fun buildMenu() {
    val mb = menuBox ?: return
    mb.removeAllViews()
    val white = Color.WHITE
    val soft = Color.argb(170, 255, 255, 255)
    val line = View(this)
    line.setBackgroundColor(Color.argb(60, 255, 255, 255))
    mb.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(1)))
    val cur = LoosePrefs.currentCat(this)
    for (name in LoosePrefs.categories(this)) {
      val r = FrameLayout(this)
      val t = TextView(this)
      t.text = (if (name == cur) "✓  " else "     ") + name
      t.setTextColor(if (name == cur) white else soft)
      t.textSize = 15f
      t.setPadding(px(16), px(11), px(44), px(11))
      t.setOnClickListener { LoosePrefs.setCurrentCat(this, name); rebuildKeepOpen(); menuBox?.visibility = View.GONE }
      r.addView(t, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
      if (LoosePrefs.categories(this).size > 1) {
        val x = TextView(this)
        x.text = "✕"
        x.setTextColor(soft)
        x.textSize = 14f
        x.setPadding(px(12), px(11), px(16), px(11))
        x.setOnClickListener { LoosePrefs.deleteCategory(this, name); rebuildKeepOpen() }
        r.addView(x, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
      }
      mb.addView(r, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    // + New category
    val holder = FrameLayout(this)
    val add = TextView(this)
    add.text = "＋  New category"
    add.setTextColor(white)
    add.textSize = 15f
    add.setPadding(px(16), px(11), px(16), px(13))
    holder.addView(add, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    add.setOnClickListener {
      holder.removeAllViews()
      val ne = EditText(this)
      ne.background = null
      ne.setTextColor(white)
      ne.setHintTextColor(soft)
      ne.hint = "Name, then Enter"
      ne.textSize = 15f
      ne.setSingleLine(true)
      ne.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
      ne.setPadding(px(16), px(11), px(16), px(13))
      ne.setOnEditorActionListener { _, _, _ ->
        val n = ne.text.toString().trim()
        if (n.isNotEmpty()) { LoosePrefs.addCategory(this, n); rebuildKeepOpen(); menuBox?.visibility = View.GONE }
        true
      }
      holder.addView(ne, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
      ne.requestFocus()
    }
    mb.addView(holder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
  }

  // --------------------------------------------------------------------- send --
  private fun send() {
    val et = input ?: return
    val text = et.text.toString().trim()
    if (text.isEmpty()) return
    try {
      LoosePrefs.addIdea(this, text, LoosePrefs.currentCat(this))
      draft = ""
      et.setText("")
      toast("Saved in " + LoosePrefs.currentCat(this))
      if (COLLAPSE_AFTER_SEND) closePanel() else bumpIdle()
    } catch (e: Exception) {
      toast("Not saved: " + (e.message ?: "error"))
    }
  }

  private fun toast(msg: String) {
    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
  }

  // ------------------------------------------------------------------- views --
  /** Closes the field when Back is pressed, and reports outside taps and activity for auto-collapse. */
  private class PanelLayout(
    context: Context,
    private val onBack: () -> Unit,
    private val onOutside: () -> Unit,
    private val onActivity: () -> Unit
  ) : LinearLayout(context) {
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
      if (ev.action == MotionEvent.ACTION_OUTSIDE) onOutside() else onActivity()
      return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
      if (event.keyCode == KeyEvent.KEYCODE_BACK) {
        if (event.action == KeyEvent.ACTION_UP) onBack()
        return true
      }
      return super.dispatchKeyEvent(event)
    }
  }

  /** The + and paper-plane icons, drawn in code so no image resources are needed. */
  private class IconView(context: Context, private val kind: Int) : View(context) {
    companion object {
      const val PLUS = 0
      const val SEND = 1
      const val TAG = 2
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      color = Color.WHITE
      strokeCap = Paint.Cap.ROUND
      strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
      val s = width / 24f
      paint.strokeWidth = 2f * s
      if (kind == PLUS) {
        canvas.drawLine(12 * s, 5 * s, 12 * s, 19 * s, paint)
        canvas.drawLine(5 * s, 12 * s, 19 * s, 12 * s, paint)
      } else if (kind == TAG) {
        val p = Path()
        p.moveTo(3 * s, 4 * s); p.lineTo(12 * s, 4 * s); p.lineTo(21 * s, 13 * s)
        p.lineTo(13 * s, 21 * s); p.lineTo(3 * s, 11 * s); p.close()
        canvas.drawPath(p, paint)
        canvas.drawCircle(8 * s, 9 * s, 1.3f * s, paint)
      } else {
        val p = Path()
        p.moveTo(21 * s, 3 * s)
        p.lineTo(10 * s, 14 * s)
        p.moveTo(21 * s, 3 * s)
        p.lineTo(14 * s, 21 * s)
        p.lineTo(10 * s, 14 * s)
        p.lineTo(3 * s, 10 * s)
        p.close()
        canvas.drawPath(p, paint)
      }
    }
  }
}
