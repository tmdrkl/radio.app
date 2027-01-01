package app.radio.prime

import android.app.Activity
import android.media.AudioManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.AdapterView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        private const val PLAYLIST_TTL_MS = 21600000L // 6 hours
        private const val COUNTRIES_TTL_MS = 86400000L // 24 hours
        private const val IP_LOCATION_TTL_MS = 86400000L // 24 hours
        private const val KEY_COUNTRIES = "countries"
        private const val KEY_FAVORITES = "favorite_stations"
        private const val KEY_RECENTS = "recent_stations"
        private const val MAX_RECENTS = 20
        private const val PREFS_CACHE = "radio_cache"
        private const val PREF_SELECTED_COUNTRY = "selected_country_code" // "ALL" or ISO code; absent = auto-detect
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val stationMemoryCache = ConcurrentHashMap<String, List<Station>>()
    private val keyHandler = Handler(Looper.getMainLooper())
    private val t9Finalize = Runnable { pendingT9Digit = null; pendingT9Count = 0; pendingT9Position = -1 }
    private val t9Letters = mapOf(
        2 to "abc", 3 to "def", 4 to "ghi", 5 to "jkl", 6 to "mno",
        7 to "pqrs", 8 to "tuv", 9 to "wxyz", 1 to ".,?!'"
    )
    private var pendingT9Digit: Int? = null
    private var pendingT9Count = 0
    private var pendingT9Position = -1
    private var lastT9Press = 0L
    private var currentStation: Station? = null
    private var playbackService: RadioPlaybackService? = null
    private var serviceBound = false
    private val playbackConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            playbackService = (binder as? RadioPlaybackService.LocalBinder)?.service()
            playbackService?.sendCurrentState()
        }
        override fun onServiceDisconnected(name: ComponentName?) { playbackService = null }
    }
    private val playbackReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RadioPlaybackService.ACTION_STATE) applyPlaybackState(intent)
        }
    }
    private lateinit var searchField: EditText
    private lateinit var status: TextView
    private lateinit var results: LinearLayout
    private lateinit var nowPlaying: TextView
    private lateinit var nowDetail: TextView
    private lateinit var toggleButton: ImageButton
    private lateinit var favoriteIndicator: TextView
    private lateinit var countrySpinner: Spinner
    private lateinit var sourceLabel: TextView
    private lateinit var sleepTimerButton: View
    private lateinit var sleepTimerIcon: ImageView
    private lateinit var sleepTimerCountdown: TextView
    private var sleepTimerEndMs: Long = 0L
    private val sleepTimerTick = object : Runnable {
        override fun run() {
            updateSleepTimerLabel()
            if (sleepTimerEndMs > System.currentTimeMillis()) {
                keyHandler.postDelayed(this, 1000)
            }
        }
    }
    private var countries: List<Country> = emptyList()
    private var currentCountry: String? = null
    private var selectedCountryCode: String? = null
    private var loadingCountries = true
    private var showingFavorites = false
    private var showingRecents = false
    private var suppressSpinnerSelection = false
    private var lastBrowseCountryCode: String? = null // null = All countries
    private lateinit var gestureDetector: android.view.GestureDetector
    private var apiHosts = listOf(
        "https://de1.api.radio-browser.info",
        "https://fi1.api.radio-browser.info",
        "https://all.api.radio-browser.info"
    )
    @Volatile private var lastApiError = "No directory server responded"

    private val ink = Color.rgb(244, 243, 236)
    private val muted = Color.rgb(156, 159, 150)
    private val lime = Color.rgb(197, 243, 107)
    private val panel = Color.rgb(32, 35, 29)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = Color.rgb(16, 18, 15)
            window.navigationBarColor = Color.rgb(16, 18, 15)
        }
        setContentView(R.layout.activity_main)
        // The window draws behind the navigation bar on small-screen devices, which
        // hid the bottom bar (incl. Stop). Reserve the nav bar's height at the bottom.
        val rootLayout: View = findViewById(R.id.root_layout)
        val navBarHeight = navigationBarHeightPx()
        if (navBarHeight > 0) {
            rootLayout.setPadding(
                rootLayout.paddingLeft,
                rootLayout.paddingTop,
                rootLayout.paddingRight,
                rootLayout.paddingBottom + navBarHeight
            )
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 301)
        }

        searchField = findViewById(R.id.et_station)
        status = findViewById(R.id.tv_status)
        results = findViewById(R.id.station_results)
        nowPlaying = findViewById(R.id.tv_now_playing)
        nowDetail = findViewById(R.id.tv_now_detail)
        showNowPlaying("Choose a station", "Live radio")
        toggleButton = findViewById(R.id.btn_toggle)
        favoriteIndicator = findViewById(R.id.tv_favorite_indicator)
        sleepTimerButton = findViewById(R.id.btn_sleep_timer)
        sleepTimerIcon = findViewById(R.id.iv_sleep_timer_icon)
        sleepTimerCountdown = findViewById(R.id.tv_sleep_timer_countdown)
        sleepTimerIcon.setImageDrawable(SleepTimerIcon(lime))
        sleepTimerButton.setOnClickListener { showSleepTimerPicker() }
        updateSleepTimerLabel()
        setPlaybackIcon(false)
        updateFavoriteIndicator()
        countrySpinner = findViewById(R.id.sp_country)
        sourceLabel = findViewById(R.id.tv_source)
        val sourceButton = findViewById<Button>(R.id.btn_source)
        val sourceRow: View = findViewById(R.id.country_box)
        val searchRow: View = findViewById(R.id.country_row)
        sourceRow.background = rounded(panel, 10)
        searchRow.background = rounded(panel, 10)
        searchField.onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
            setOutline(searchRow, focused, panel, 10)
        }
        setFocusOutline(sourceButton, Color.rgb(52, 56, 47), 8)
        setFocusOutline(toggleButton, lime, 8)
        setFocusOutline(findViewById(R.id.btn_stop), Color.rgb(52, 56, 47), 8)
        findViewById<ImageButton>(R.id.btn_stop).setImageDrawable(StopIcon(ink))
        sourceButton.setOnClickListener { showSourcePicker() }
        val menuButton: View = findViewById(R.id.btn_menu)
        menuButton.setOnClickListener { toggleControls() }
        findViewById<View>(R.id.tv_title).setOnClickListener { showAbout() }
        gestureDetector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: android.view.MotionEvent?,
                e2: android.view.MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                if (Math.abs(dx) > Math.abs(dy) * 1.5f && Math.abs(dx) > dp(80) && Math.abs(velocityX) > 200f) {
                    cycleSource()
                    return true
                }
                return false
            }
        })
        countrySpinner.adapter = countryAdapter(listOf("Loading countries…"))
        countrySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!loadingCountries && !suppressSpinnerSelection && position >= 0) applySourceSelection(position)
            }
        }
        countrySpinner.setOnTouchListener { _, _ ->
            if (countries.isEmpty() && !loadingCountries) loadCountries()
            false
        }

        findViewById<Button>(R.id.btn_search).setOnClickListener { search() }
        searchField.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                search()
                true
            } else false
        }
        toggleButton.setOnClickListener { togglePlayback() }
        findViewById<ImageButton>(R.id.btn_stop).setOnClickListener { stopPlayback() }
        loadCountries()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(RadioPlaybackService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(playbackReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(playbackReceiver, filter)
        }
        serviceBound = bindService(Intent(this, RadioPlaybackService::class.java), playbackConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (serviceBound) {
            unbindService(playbackConnection)
            serviceBound = false
        }
        playbackService = null
        try { unregisterReceiver(playbackReceiver) } catch (_: IllegalArgumentException) { }
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (::gestureDetector.isInitialized) gestureDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> { changeVolume(AudioManager.ADJUST_LOWER); return true }
                KeyEvent.KEYCODE_POUND -> { changeVolume(AudioManager.ADJUST_RAISE); return true }
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> {
                    if (::toggleButton.isInitialized) toggleButton.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> { toggleControls(); return true }
            }
        }
        if (::searchField.isInitialized && searchField.hasFocus() && event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                search()
                return true
            }
            val digit = when (event.keyCode) {
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> 1
                KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> 2
                KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> 3
                KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> 4
                KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> 5
                KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> 6
                KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> 7
                KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> 8
                KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> 9
                else -> null
            }
            if (digit != null) {
                addT9Digit(digit)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun addT9Digit(digit: Int) {
        val letters = t9Letters[digit] ?: return
        val now = System.currentTimeMillis()
        val editable = searchField.text
        val canCycle = pendingT9Digit == digit && now - lastT9Press < 1100 &&
            pendingT9Position >= 0 && pendingT9Position < editable.length &&
            searchField.selectionStart == pendingT9Position + 1
        if (canCycle) {
            pendingT9Count = (pendingT9Count + 1) % letters.length
            editable.replace(pendingT9Position, pendingT9Position + 1, letters[pendingT9Count].toString())
            searchField.setSelection(pendingT9Position + 1)
        } else {
            val start = searchField.selectionStart.coerceAtLeast(0)
            val end = searchField.selectionEnd.coerceAtLeast(start)
            editable.replace(start, end, letters[0].toString())
            pendingT9Position = start
            pendingT9Count = 0
            searchField.setSelection(start + 1)
        }
        pendingT9Digit = digit
        lastT9Press = now
        keyHandler.removeCallbacks(t9Finalize)
        keyHandler.postDelayed(t9Finalize, 1100)
    }

    private fun searchFieldIsFocused(): Boolean = ::searchField.isInitialized && searchField.hasFocus()

    private fun applySourceSelection(position: Int) {
        val wasSpecial = showingFavorites || showingRecents
        when (position) {
            0 -> {
                saveSelectedCountry("FAV")
                showingFavorites = true
                showingRecents = false
                currentCountry = "Favorites"
                selectedCountryCode = null
                showFavorites()
            }
            1 -> {
                saveSelectedCountry("RECENT")
                showingFavorites = false
                showingRecents = true
                currentCountry = "Recent"
                selectedCountryCode = null
                showRecents()
            }
            2 -> {
                saveSelectedCountry(null)
                lastBrowseCountryCode = null
                saveLastBrowseCountry(null)
                showingFavorites = false
                showingRecents = false
                currentCountry = "All countries"
                selectedCountryCode = null
                loadAllStations()
            }
            else -> {
                val country = countries.getOrNull(position - 3) ?: return
                val needsReload = wasSpecial || currentCountry != country.name || selectedCountryCode != country.code
                saveSelectedCountry(country.code)
                lastBrowseCountryCode = country.code
                saveLastBrowseCountry(country.code)
                showingFavorites = false
                showingRecents = false
                currentCountry = country.name
                selectedCountryCode = country.code
                if (needsReload) loadCountryStations(country)
            }
        }
        updateSourceLabel()
    }

    private fun selectSourceFavorites() {
        if (!::countrySpinner.isInitialized) return
        suppressSpinnerSelection = true
        if (countrySpinner.selectedItemPosition != 0) countrySpinner.setSelection(0, false)
        suppressSpinnerSelection = false
        applySourceSelection(0)
    }

    private fun selectSourceRecents() {
        if (!::countrySpinner.isInitialized) return
        suppressSpinnerSelection = true
        if (countrySpinner.selectedItemPosition != 1) countrySpinner.setSelection(1, false)
        suppressSpinnerSelection = false
        applySourceSelection(1)
    }

    private fun selectSourceBrowse() {
        if (!::countrySpinner.isInitialized) return
        val targetIndex = lastBrowseCountryCode?.let { code ->
            countries.indexOfFirst { it.code.equals(code, ignoreCase = true) }.takeIf { it >= 0 }?.plus(3)
        } ?: 2
        suppressSpinnerSelection = true
        if (countrySpinner.selectedItemPosition != targetIndex) countrySpinner.setSelection(targetIndex, false)
        suppressSpinnerSelection = false
        applySourceSelection(targetIndex)
    }

    private fun updateSourceLabel() {
        if (!::sourceLabel.isInitialized) return
        sourceLabel.text = when {
            showingFavorites -> "★ Favorites"
            showingRecents -> "Recent"
            selectedCountryCode == null -> "All countries"
            else -> countries.firstOrNull { it.code == selectedCountryCode }?.name ?: currentCountry ?: "All countries"
        }
    }

    private fun cycleSource() {
        when {
            showingFavorites -> selectSourceRecents()
            showingRecents -> selectSourceBrowse()
            else -> if (loadFavorites().isNotEmpty()) selectSourceFavorites() else selectSourceRecents()
        }
    }

    private fun showAbout() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.4"
        } catch (_: Exception) {
            "1.0.4"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Radio")
            .setMessage("radio.app v$version\n\nA lightweight internet radio player for D-pad and keypad devices.\n\nStation data: Radio Browser (public domain)\nLicense: MIT\n\nhttps://github.com/tmdrkl/radio.app")
            .setPositiveButton("OK", null)
            .setNeutralButton("GitHub") { _, _ ->
                try {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/tmdrkl/radio.app")))
                } catch (_: Exception) { }
            }
            .show()
    }

    private fun toggleControls() {
        val sourceRow = findViewById<View>(R.id.country_box)
        val searchRow = findViewById<View>(R.id.country_row)
        val show = sourceRow.visibility != View.VISIBLE
        sourceRow.visibility = if (show) View.VISIBLE else View.GONE
        searchRow.visibility = if (show) View.VISIBLE else View.GONE
        if (show && ::searchField.isInitialized) {
            searchField.requestFocus()
            searchField.setSelection(searchField.text.length)
        }
    }

    private fun showSourcePicker() {
        if (!::countrySpinner.isInitialized) return
        val items = mutableListOf<String>()
        items.add("★ Favorites")
        items.add("Recent")
        items.add("All countries")
        countries.forEach { items.add("${it.name} · ${it.stationCount} stations") }
        val current = when {
            showingFavorites -> 0
            showingRecents -> 1
            selectedCountryCode == null -> 2
            else -> countries.indexOfFirst { it.code == selectedCountryCode }.let { if (it >= 0) it + 3 else 2 }
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Select source")
            .setSingleChoiceItems(items.toTypedArray(), current) { dialog, which ->
                if (which in 0 until countrySpinner.count) {
                    suppressSpinnerSelection = true
                    if (countrySpinner.selectedItemPosition != which) countrySpinner.setSelection(which, false)
                    suppressSpinnerSelection = false
                    applySourceSelection(which)
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSleepTimerPicker() {
        val options = arrayOf("Off", "15 minutes", "30 minutes", "45 minutes", "60 minutes")
        val minutes = intArrayOf(0, 15, 30, 45, 60)
        val remaining = (sleepTimerEndMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val checked = when {
            remaining <= 0L -> 0
            remaining <= 16 * 60_000L -> 1
            remaining <= 31 * 60_000L -> 2
            remaining <= 46 * 60_000L -> 3
            else -> 4
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Sleep timer")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                setSleepTimerMinutes(minutes[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setSleepTimerMinutes(minutes: Int) {
        if (minutes > 0 && currentStation == null && playbackService?.isActive != true) {
            Toast.makeText(this, "Play a station first", Toast.LENGTH_SHORT).show()
            return
        }
        startService(
            Intent(this, RadioPlaybackService::class.java)
                .setAction(RadioPlaybackService.ACTION_SLEEP_TIMER)
                .putExtra(RadioPlaybackService.EXTRA_SLEEP_MINUTES, minutes)
        )
        if (minutes <= 0) {
            sleepTimerEndMs = 0L
        } else {
            sleepTimerEndMs = System.currentTimeMillis() + minutes * 60_000L
        }
        updateSleepTimerLabel()
        val message = if (minutes <= 0) "Sleep timer off" else "Sleep timer: $minutes min"
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateSleepTimerLabel() {
        if (!::sleepTimerButton.isInitialized) return
        val remaining = (sleepTimerEndMs - System.currentTimeMillis()).coerceAtLeast(0L)
        keyHandler.removeCallbacks(sleepTimerTick)
        val baseColor = if (remaining > 0L) Color.rgb(46, 52, 38) else Color.rgb(48, 53, 42)
        setOutline(sleepTimerButton, sleepTimerButton.isFocused, baseColor, 8)
        sleepTimerButton.onFocusChangeListener = View.OnFocusChangeListener { focusedView, focused ->
            val currentBase = if ((sleepTimerEndMs - System.currentTimeMillis()).coerceAtLeast(0L) > 0L) {
                Color.rgb(46, 52, 38)
            } else {
                Color.rgb(48, 53, 42)
            }
            setOutline(focusedView, focused, currentBase, 8)
        }
        if (remaining > 0L) {
            val totalSeconds = ((remaining + 999) / 1000)
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            sleepTimerCountdown.text = if (minutes >= 60) {
                String.format("%d:%02d", minutes / 60, minutes % 60)
            } else {
                String.format("%02d:%02d", minutes, seconds)
            }
            sleepTimerCountdown.visibility = View.VISIBLE
            sleepTimerIcon.visibility = View.GONE
            keyHandler.postDelayed(sleepTimerTick, 1000)
        } else {
            sleepTimerEndMs = 0L
            sleepTimerCountdown.visibility = View.GONE
            sleepTimerIcon.visibility = View.VISIBLE
        }
    }

    private fun changeVolume(direction: Int) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun countryAdapter(items: List<String>) = ArrayAdapter(
        this,
        android.R.layout.simple_spinner_item,
        items
    ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun loadCountries() {
        loadingCountries = true
        countrySpinner.adapter = countryAdapter(listOf("Loading countries…"))
        status.text = "LOADING COUNTRIES…"
        worker.execute {
            val cachedEntry = readCacheEntry(KEY_COUNTRIES)
            var found: List<Country>? = if (cachedEntry != null && isFresh(cachedEntry, COUNTRIES_TTL_MS)) {
                parseCountries(cachedEntry.second)?.takeIf { it.isNotEmpty() }
            } else null
            if (found == null) {
                discoverApiHosts()
                val json = fetchPath("/json/countries?order=stationcount&reverse=true")
                val fetched = json?.let { parseCountries(it) }
                found = when {
                    json != null && !fetched.isNullOrEmpty() -> {
                        writeCache(KEY_COUNTRIES, json)
                        fetched
                    }
                    fetched != null -> fetched
                    else -> cachedEntry?.let { parseCountries(it.second) } // stale cache on network failure
                }
            }
            val savedSelection = readSavedCountrySelection()
            val useSavedFavorites = savedSelection == "FAV"
            val useSavedRecents = savedSelection == "RECENT"
            val useSavedAll = savedSelection == "ALL"
            val savedCountryCode = if (savedSelection != null && !useSavedFavorites && !useSavedRecents && !useSavedAll) savedSelection else null
            val storedLastBrowse = readLastBrowseCountry()
            lastBrowseCountryCode = when {
                savedCountryCode != null -> savedCountryCode
                useSavedAll -> null
                else -> storedLastBrowse
            }
            var detectedLocation: IpLocation? = readCachedIpLocation()
            if (detectedLocation == null && found != null) {
                detectedLocation = detectIpLocation()
                detectedLocation?.let { saveIpLocation(it) }
            }
            val sortedFound = found?.let { sortCountriesByProximity(it, detectedLocation) }
            val savedCountryIndex = if (sortedFound != null && savedCountryCode != null) {
                sortedFound.indexOfFirst { it.code.equals(savedCountryCode, ignoreCase = true) }
            } else null
            val useSavedCountry = savedCountryIndex != null && savedCountryIndex >= 0
            val needsDefault = sortedFound != null && !useSavedFavorites && !useSavedRecents && !useSavedAll && !useSavedCountry
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (sortedFound == null) {
                    loadingCountries = false
                    countrySpinner.adapter = countryAdapter(listOf("★ Favorites", "Recent", "Directory error · tap to retry"))
                    when {
                        useSavedFavorites -> {
                            showingFavorites = true
                            showingRecents = false
                            currentCountry = "Favorites"
                            selectedCountryCode = null
                            countrySpinner.setSelection(0, false)
                            showFavorites()
                        }
                        useSavedRecents -> {
                            showingFavorites = false
                            showingRecents = true
                            currentCountry = "Recent"
                            selectedCountryCode = null
                            countrySpinner.setSelection(1, false)
                            showRecents()
                        }
                        else -> {
                            status.text = "DIRECTORY ERROR · ${lastApiError.take(34)}"
                        }
                    }
                    updateSourceLabel()
                    return@runOnUiThread
                }
                countries = sortedFound
                loadingCountries = true
                countrySpinner.adapter = countryAdapter(listOf("★ Favorites", "Recent", "All countries") + sortedFound.map { "${it.name} · ${it.stationCount} stations" })
                val detectedIndex = if (needsDefault) {
                    detectedLocation?.let { location ->
                        sortedFound.indexOfFirst { it.code.equals(location.code, ignoreCase = true) }
                            .takeIf { it >= 0 }
                            ?: sortedFound.indexOfFirst { location.name.isNotBlank() && it.name.equals(location.name, ignoreCase = true) }
                    } ?: -1
                } else -1
                val indonesiaIndex = sortedFound.indexOfFirst { it.name.equals("Indonesia", ignoreCase = true) }
                val defaultIndex = when {
                    useSavedCountry -> savedCountryIndex ?: -1
                    useSavedFavorites || useSavedRecents || useSavedAll -> -1
                    detectedIndex >= 0 -> detectedIndex
                    else -> indonesiaIndex
                }
                val defaultCountry = sortedFound.getOrNull(defaultIndex)
                when {
                    useSavedFavorites -> {
                        showingFavorites = true
                        showingRecents = false
                        currentCountry = "Favorites"
                        selectedCountryCode = null
                        countrySpinner.setSelection(0, false)
                        loadingCountries = false
                        showFavorites()
                    }
                    useSavedRecents -> {
                        showingFavorites = false
                        showingRecents = true
                        currentCountry = "Recent"
                        selectedCountryCode = null
                        countrySpinner.setSelection(1, false)
                        loadingCountries = false
                        showRecents()
                    }
                    defaultCountry != null -> {
                        showingFavorites = false
                        showingRecents = false
                        currentCountry = defaultCountry.name
                        selectedCountryCode = defaultCountry.code
                        lastBrowseCountryCode = defaultCountry.code
                        saveLastBrowseCountry(defaultCountry.code)
                        countrySpinner.setSelection(defaultIndex + 3, false)
                        loadingCountries = false
                        loadCountryStations(defaultCountry)
                    }
                    else -> {
                        showingFavorites = false
                        showingRecents = false
                        currentCountry = "All countries"
                        selectedCountryCode = null
                        lastBrowseCountryCode = null
                        saveLastBrowseCountry(null)
                        countrySpinner.setSelection(2, false)
                        loadingCountries = false
                        loadAllStations()
                    }
                }
                updateSourceLabel()
            }
        }
    }

    private val countryCentroids: Map<String, Pair<Double, Double>> by lazy { loadCountryCentroids() }

    private fun loadCountryCentroids(): Map<String, Pair<Double, Double>> {
        return try {
            resources.openRawResource(R.raw.country_centroids).bufferedReader().useLines { lines ->
                lines.drop(1).mapNotNull { line ->
                    val parts = line.split(",")
                    if (parts.size < 3) return@mapNotNull null
                    val code = parts[0].trim().uppercase()
                    val lat = parts[1].trim().toDoubleOrNull() ?: return@mapNotNull null
                    val lon = parts[2].trim().toDoubleOrNull() ?: return@mapNotNull null
                    if (code.length == 2) code to (lat to lon) else null
                }.toMap()
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    private fun sortCountriesByProximity(countries: List<Country>, location: IpLocation?): List<Country> {
        if (location == null) return countries.sortedByDescending { it.stationCount }
        val target = (location.lat?.let { lat -> location.lon?.let { lon -> lat to lon } })
            ?: countryCentroids[location.code.uppercase()]
        val detectedCode = location.code.uppercase()
        return countries.sortedWith(
            compareBy<Country> { if (it.code.uppercase() == detectedCode) 0 else 1 }
                .thenBy { country ->
                    val c = countryCentroids[country.code.uppercase()]
                    if (target != null && c != null) distanceKm(target.first, target.second, c.first, c.second) else Double.MAX_VALUE
                }
                .thenByDescending { it.stationCount }
        )
    }

    private fun detectIpLocation(): IpLocation? {
        val endpoints = listOf(
            "https://ipapi.co/json/",
            "https://ipwho.is/",
            "http://ip-api.com/json/"
        )
        for (endpoint in endpoints) {
            val body = fetchTextOrNull(endpoint) ?: continue
            parseIpLocation(body)?.let { return it }
        }
        return null
    }

    private fun parseIpLocation(body: String): IpLocation? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("{")) {
            val code = trimmed.uppercase()
            return if (code.length == 2 && code.all { it in 'A'..'Z' }) IpLocation(code, "") else null
        }
        return try {
            val json = JSONObject(trimmed)
            if (json.optBoolean("error", false)) return null
            if (json.has("success") && !json.optBoolean("success")) return null
            if (json.optString("status").equals("fail", ignoreCase = true)) return null
            val code = listOf("country_code", "countryCode")
                .firstNotNullOfOrNull { field -> json.optString(field).trim().takeIf { it.isNotEmpty() } }
                ?.uppercase() ?: return null
            if (code.length != 2 || !code.all { it in 'A'..'Z' }) return null
            val name = listOf("country_name", "country")
                .firstNotNullOfOrNull { field -> json.optString(field).trim().takeIf { it.isNotEmpty() } }
                .orEmpty()
            val lat = listOf("latitude", "lat").firstNotNullOfOrNull { field ->
                if (json.has(field)) json.optDouble(field).takeIf { !it.isNaN() } else null
            }
            val lon = listOf("longitude", "lon", "lng").firstNotNullOfOrNull { field ->
                if (json.has(field)) json.optDouble(field).takeIf { !it.isNaN() } else null
            }
            IpLocation(code, name, lat, lon)
        } catch (_: Exception) { null }
    }

    private fun fetchTextOrNull(urlString: String): String? {
        val connection = try {
            (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                setRequestProperty("User-Agent", "RadioWorld/1.0")
                setRequestProperty("Accept", "application/json, text/plain")
            }
        } catch (_: Exception) { return null }
        return try {
            if (connection.responseCode in 200..299) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun cacheFile(key: String): File {
        val safe = key.map { char ->
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '_' || char == '-') char else '_'
        }.joinToString("").take(48)
        return File(cacheDir, "rc_${safe}_${key.hashCode()}.cache")
    }

    private fun readCacheEntry(key: String): Pair<Long, String>? = try {
        val file = cacheFile(key)
        if (!file.isFile) null else {
            val text = file.readText()
            val separator = text.indexOf('\n')
            if (separator <= 0) null else {
                val savedAt = text.substring(0, separator).toLongOrNull()
                if (savedAt == null) null else savedAt to text.substring(separator + 1)
            }
        }
    } catch (_: Exception) { null }

    private fun writeCache(key: String, body: String) {
        try {
            cacheFile(key).writeText("${System.currentTimeMillis()}\n$body")
        } catch (_: Exception) { }
    }

    private fun isFresh(entry: Pair<Long, String>, ttlMs: Long): Boolean =
        System.currentTimeMillis() - entry.first in 0..ttlMs

    private fun cacheStationsInMemory(key: String, stations: List<Station>) {
        // Bound growth from repeated searches; station lists are cheap to reload from disk cache.
        if (stationMemoryCache.size >= 80) stationMemoryCache.clear()
        stationMemoryCache[key] = stations
    }

    private fun readCachedIpLocation(): IpLocation? {
        val prefs = getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE)
        val code = prefs.getString("ip_country_code", null)?.trim().orEmpty()
        val savedAt = prefs.getLong("ip_country_at", 0L)
        if (code.length != 2 || savedAt <= 0L || System.currentTimeMillis() - savedAt !in 0..IP_LOCATION_TTL_MS) return null
        val lat = prefs.getString("ip_country_lat", null)?.toDoubleOrNull()
        val lon = prefs.getString("ip_country_lon", null)?.toDoubleOrNull()
        return IpLocation(code.uppercase(), prefs.getString("ip_country_name", "").orEmpty(), lat, lon)
    }

    private fun saveIpLocation(location: IpLocation) {
        val editor = getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).edit()
            .putString("ip_country_code", location.code)
            .putString("ip_country_name", location.name)
            .putLong("ip_country_at", System.currentTimeMillis())
        if (location.lat != null) editor.putString("ip_country_lat", location.lat.toString()) else editor.remove("ip_country_lat")
        if (location.lon != null) editor.putString("ip_country_lon", location.lon.toString()) else editor.remove("ip_country_lon")
        editor.apply()
    }

    private fun saveSelectedCountry(countryCode: String?) {
        val value = countryCode?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: "ALL"
        getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).edit()
            .putString(PREF_SELECTED_COUNTRY, value)
            .apply()
    }

    private fun readSavedCountrySelection(): String? =
        getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).getString(PREF_SELECTED_COUNTRY, null)

    private fun saveLastBrowseCountry(code: String?) {
        val value = code?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: "ALL"
        getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).edit()
            .putString("last_browse_country_code", value)
            .apply()
    }

    private fun readLastBrowseCountry(): String? {
        val value = getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).getString("last_browse_country_code", null)
        return if (value == null || value == "ALL") null else value
    }

    private fun loadCountryStations(country: Country, forceRefresh: Boolean = false) {
        loadStationList(
            cacheKey = "country_${country.code}",
            path = "/json/stations/bycountrycodeexact/${country.code}?limit=100&order=clickcount&reverse=true&hidebroken=true",
            loadingText = "LOADING ${country.name.uppercase()} STATIONS…",
            emptyText = "NO STATIONS FOUND IN ${country.name.uppercase()}",
            successText = { count -> "$count POPULAR STATIONS · ${country.name.uppercase()}" },
            forceRefresh = forceRefresh,
            isCurrent = { currentCountry == country.name }
        )
    }

    private fun loadAllStations(forceRefresh: Boolean = false) {
        loadStationList(
            cacheKey = "all_popular",
            path = "/json/stations/search?limit=100&order=clickcount&reverse=true&hidebroken=true",
            loadingText = "LOADING POPULAR STATIONS · ALL COUNTRIES…",
            emptyText = "NO STATIONS FOUND",
            successText = { count -> "$count POPULAR STATIONS · ALL COUNTRIES" },
            forceRefresh = forceRefresh,
            isCurrent = { currentCountry == "All countries" }
        )
    }

    private fun loadStationList(
        cacheKey: String,
        path: String,
        loadingText: String,
        emptyText: String,
        successText: (Int) -> String,
        forceRefresh: Boolean,
        isCurrent: () -> Boolean
    ) {
        fun render(stations: List<Station>) {
            clearStationBounce()
            results.removeAllViews()
            if (stations.isEmpty()) {
                status.text = emptyText
            } else {
                status.text = successText(stations.size)
                val favs = favoriteUrls()
                stations.forEachIndexed { index, station -> addStationRow(station, index, favs.contains(station.streamUrl)) }
            }
        }

        if (!forceRefresh) {
            stationMemoryCache[cacheKey]?.let { cached ->
                render(cached)
                return
            }
        }
        clearStationBounce()
            results.removeAllViews()
        status.text = loadingText
        worker.execute {
            // Disk cache is read/written on the worker; memory cache covers same-session revisits.
            val cachedEntry = readCacheEntry(cacheKey)
            var stations: List<Station>? = if (!forceRefresh && cachedEntry != null && isFresh(cachedEntry, PLAYLIST_TTL_MS)) {
                parseStations(cachedEntry.second)?.takeIf { it.isNotEmpty() }
            } else null
            if (stations == null) {
                val json = fetchPath(path)
                val fetched = json?.let { parseStations(it) }
                stations = when {
                    json != null && !fetched.isNullOrEmpty() -> {
                        writeCache(cacheKey, json)
                        fetched
                    }
                    fetched != null -> fetched
                    else -> cachedEntry?.let { parseStations(it.second) } // stale cache on network failure
                }
            }
            if (!stations.isNullOrEmpty()) cacheStationsInMemory(cacheKey, stations)
            val loadedStations = stations
            runOnUiThread {
                if (isFinishing || isDestroyed || !isCurrent()) return@runOnUiThread
                if (loadedStations == null) {
                    status.text = "DIRECTORY ERROR · ${lastApiError.take(34)}"
                } else {
                    render(loadedStations)
                }
            }
        }
    }

    private fun discoverApiHosts() {
        val connection = try {
            (URL("https://all.api.radio-browser.info/json/servers").openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("User-Agent", "RadioWorld/1.0")
            }
        } catch (_: Exception) { return }
        try {
            if (connection.responseCode in 200..299) {
                val array = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
                val discovered = (0 until array.length()).mapNotNull { index ->
                    array.optJSONObject(index)?.optString("name")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "https://$it" }
                }.distinct().shuffled()
                if (discovered.isNotEmpty()) apiHosts = discovered
            }
        } catch (error: Exception) {
            // Keep the known server fallbacks when the pool endpoint is unavailable.
            lastApiError = "server list ${error.javaClass.simpleName}"
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchPath(path: String): String? {
        var lastError = "No directory server responded"
        val hosts = apiHosts.take(4)
        val addresses = hosts.map { it + path } + hosts.map {
            it.replaceFirst("https://", "http://") + path
        }
        for (address in addresses) {
            val connection = try {
                (URL(address).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", "RadioWorld/1.0")
                }
            } catch (error: Exception) {
                lastError = error.javaClass.simpleName
                continue
            }
            try {
                val code = connection.responseCode
                if (code in 200..299) {
                    return connection.inputStream.bufferedReader().use { it.readText() }
                } else {
                    lastError = "HTTP $code"
                }
            } catch (error: Exception) {
                // Try the next available directory server.
                lastError = error.javaClass.simpleName
            } finally {
                connection.disconnect()
            }
        }
        lastApiError = lastError
        return null
    }

    private fun parseCountries(json: String): List<Country>? = try {
        val array = JSONArray(json)
        val found = mutableListOf<Country>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val name = item.optString("name").trim()
            val count = item.optInt("stationcount")
            val code = item.optString("iso_3166_1")
                .ifBlank { item.optString("countrycode") }
                .ifBlank { item.optString("code") }
                .uppercase()
            if (name.isNotEmpty() && code.isNotEmpty() && count > 0) found.add(Country(name, code, count))
        }
        found.sortedByDescending { it.stationCount }
    } catch (_: Exception) { null }

    private fun search() {
        val query = searchField.text.toString().trim()
        if (query.isEmpty()) {
            searchField.error = null
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(searchField.windowToken, 0)
            if (showingFavorites) {
                showFavorites()
                return
            }
            if (showingRecents) {
                showRecents()
                return
            }
            val selectedCountry = countries.firstOrNull { it.code == selectedCountryCode }
            if (selectedCountry != null) {
                currentCountry = selectedCountry.name
                loadCountryStations(selectedCountry, forceRefresh = true)
            } else {
                currentCountry = "All countries"
                selectedCountryCode = null
                loadAllStations(forceRefresh = true)
            }
            return
        }
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchField.windowToken, 0)
        if (showingFavorites) {
            val matches = loadFavorites().filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.location.contains(query, ignoreCase = true) ||
                    it.tags.contains(query, ignoreCase = true)
            }
            clearStationBounce()
            results.removeAllViews()
            if (matches.isEmpty()) {
                status.text = "NO FAVORITES MATCH \"${query.uppercase()}\""
            } else {
                status.text = "${matches.size} FAVORITES FOUND"
                matches.forEachIndexed { index, station -> addStationRow(station, index, true) }
            }
            return
        }
        if (showingRecents) {
            val matches = loadRecents().filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.location.contains(query, ignoreCase = true) ||
                    it.tags.contains(query, ignoreCase = true)
            }
            clearStationBounce()
            results.removeAllViews()
            if (matches.isEmpty()) {
                status.text = "NO RECENT STATIONS MATCH \"${query.uppercase()}\""
            } else {
                status.text = "${matches.size} RECENT STATIONS FOUND"
                val favs = favoriteUrls()
                matches.forEachIndexed { index, station -> addStationRow(station, index, favs.contains(station.streamUrl)) }
            }
            return
        }
        clearStationBounce()
            results.removeAllViews()
        val countryCode = selectedCountryCode
        val countryAtSearch = currentCountry
        val countryFilter = countryCode?.let { "&countrycode=$it" }.orEmpty()
        val scope = countryAtSearch?.let { " · ${it.uppercase()}" }.orEmpty()
        status.text = "SEARCHING STATIONS$scope…"
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchPath = "/json/stations/search?name=$encoded$countryFilter&limit=20&hidebroken=true"
        val searchCacheKey = "search_${countryAtSearch}_${query.lowercase()}"
        worker.execute {
            val cachedEntry = readCacheEntry(searchCacheKey)
            var stations: List<Station>? = if (cachedEntry != null && isFresh(cachedEntry, PLAYLIST_TTL_MS)) {
                parseStations(cachedEntry.second)?.takeIf { it.isNotEmpty() }
            } else null
            if (stations == null) {
                val response = fetchPath(searchPath)
                val fetched = response?.let { parseStations(it) }
                stations = when {
                    response != null && !fetched.isNullOrEmpty() -> {
                        writeCache(searchCacheKey, response)
                        fetched
                    }
                    fetched != null -> fetched
                    else -> cachedEntry?.let { parseStations(it.second) }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || currentCountry != countryAtSearch) return@runOnUiThread
                if (stations == null) {
                    status.text = "DIRECTORY ERROR · ${lastApiError.take(34)}"
                    Toast.makeText(this, "Radio directory: $lastApiError", Toast.LENGTH_LONG).show()
                } else if (stations.isEmpty()) {
                    status.text = "NO STATIONS FOUND"
                } else {
                    status.text = "${stations.size} STATIONS FOUND · TAP TO LISTEN"
                    val favs = favoriteUrls()
                    stations.forEachIndexed { index, station -> addStationRow(station, index, favs.contains(station.streamUrl)) }
                }
            }
        }
    }

    private fun parseStations(json: String): List<Station>? = try {
        val array = JSONArray(json)
        val stations = mutableListOf<Station>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val name = item.optString("name").trim()
            val resolved = item.optString("url_resolved")
            val original = item.optString("url")
            val stream = resolved.takeIf { it.startsWith("http") } ?: original
            if (name.isNotEmpty() && stream.startsWith("http")) {
                val location = listOf(item.optString("country"), item.optString("state"))
                    .filter { it.isNotBlank() }.distinct().joinToString(" · ")
                val fallback = original.takeIf { it.startsWith("http") && it != stream }
                stations.add(Station(name, stream, fallback, location, item.optString("tags")))
            }
        }
        stations
    } catch (_: Exception) { null }

    private fun refreshRowSelection() {
        val selectedUrl = currentStation?.streamUrl
        for (i in 0 until results.childCount) {
            val row = results.getChildAt(i) as? LinearLayout ?: continue
            val isSelected = row.tag as? String == selectedUrl && selectedUrl != null
            val baseColor = if (isSelected) Color.rgb(46, 52, 38) else panel
            applyRowStyle(row, baseColor, 14)
        }
    }

    private fun addStationRow(station: Station, index: Int, favorite: Boolean) {
        val isSelected = currentStation?.streamUrl == station.streamUrl
        val baseColor = if (isSelected) Color.rgb(46, 52, 38) else panel
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(15), dp(13), dp(14), dp(13))
            isClickable = true
            isFocusable = true
            tag = station.streamUrl
        }
        applyRowStyle(row, baseColor, 14)
        if (index == 0) {
            row.id = View.generateViewId()
            row.nextFocusUpId = R.id.et_station
        }
        val number = TextView(this).apply {
            text = String.format("%02d", index + 1)
            setTextColor(lime)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        }
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = station.name
            setTextColor(ink)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val subtitle = TextView(this).apply {
            val detail = station.location.ifBlank { station.tags.split(',').firstOrNull().orEmpty() }
            text = detail.ifBlank { "Live radio" }
            setTextColor(muted)
            textSize = 12f
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        copy.addView(title)
        copy.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        row.addView(number, LinearLayout.LayoutParams(dp(36), -2))
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply {
            text = if (favorite) "★" else "›"
            textSize = if (favorite) 18f else 26f
            setTextColor(if (favorite) lime else muted)
        })
        results.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        row.setOnClickListener { playStation(station) }
        row.setOnLongClickListener {
            toggleFavoriteStation(station)
            true
        }
    }

    private fun favoriteUrls(): Set<String> = loadFavorites().map { it.streamUrl }.toSet()

    private fun loadStoredStations(key: String): MutableList<Station> {
        val raw = getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).getString(key, null)
            ?: return mutableListOf()
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<Station>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                val stream = item.optString("url").trim()
                if (name.isNotEmpty() && stream.isNotEmpty()) {
                    list.add(
                        Station(
                            name,
                            stream,
                            item.optString("fallback").takeIf { it.isNotBlank() },
                            item.optString("location"),
                            item.optString("tags")
                        )
                    )
                }
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun saveStoredStations(key: String, list: List<Station>) {
        val array = JSONArray()
        list.forEach { station ->
            array.put(JSONObject().apply {
                put("name", station.name)
                put("url", station.streamUrl)
                put("fallback", station.fallbackUrl ?: "")
                put("location", station.location)
                put("tags", station.tags)
            })
        }
        getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE).edit()
            .putString(key, array.toString())
            .apply()
    }

    private fun loadFavorites(): MutableList<Station> = loadStoredStations(KEY_FAVORITES)

    private fun saveFavorites(list: List<Station>) = saveStoredStations(KEY_FAVORITES, list)

    private fun isFavorite(station: Station?): Boolean {
        val current = station ?: return false
        return loadFavorites().any { it.streamUrl == current.streamUrl }
    }

    private fun toggleFavoriteStation(station: Station) {
        val favorites = loadFavorites()
        val existingIndex = favorites.indexOfFirst { it.streamUrl == station.streamUrl }
        if (existingIndex >= 0) {
            favorites.removeAt(existingIndex)
            saveFavorites(favorites)
            Toast.makeText(this, "Removed from favorites", Toast.LENGTH_SHORT).show()
        } else {
            favorites.add(0, station)
            saveFavorites(favorites)
            Toast.makeText(this, "Saved to favorites", Toast.LENGTH_SHORT).show()
        }
        updateFavoriteIndicator()
        refreshRowSelection()
        if (showingFavorites) showFavorites()
        if (showingRecents) showRecents()
    }

    private fun updateFavoriteIndicator() {
        if (!::favoriteIndicator.isInitialized) return
        val favorite = isFavorite(currentStation)
        favoriteIndicator.text = if (favorite) "★" else "☆"
        favoriteIndicator.setTextColor(if (favorite) lime else muted)
        favoriteIndicator.alpha = if (currentStation == null) 0.45f else 1f
        favoriteIndicator.contentDescription = if (favorite) "Favorited" else "Not favorited"
    }

    private fun showFavorites() {
        clearStationBounce()
            results.removeAllViews()
        val favorites = loadFavorites()
        if (favorites.isEmpty()) {
            status.text = "NO FAVORITES YET · TAP ★ TO SAVE A STATION"
        } else {
            status.text = "${favorites.size} FAVORITE STATIONS"
            favorites.forEachIndexed { index, station -> addStationRow(station, index, true) }
        }
    }

    private fun loadRecents(): MutableList<Station> = loadStoredStations(KEY_RECENTS)

    private fun saveRecents(list: List<Station>) = saveStoredStations(KEY_RECENTS, list)

    private fun addRecent(station: Station) {
        val recents = loadRecents()
        recents.removeAll { it.streamUrl == station.streamUrl }
        recents.add(0, station)
        if (recents.size > MAX_RECENTS) {
            saveRecents(recents.take(MAX_RECENTS))
        } else {
            saveRecents(recents)
        }
    }

    private fun showRecents() {
        clearStationBounce()
            results.removeAllViews()
        val recents = loadRecents()
        if (recents.isEmpty()) {
            status.text = "NO RECENT STATIONS YET"
        } else {
            status.text = "${recents.size} RECENT STATIONS"
            val favs = favoriteUrls()
            recents.forEachIndexed { index, station -> addStationRow(station, index, favs.contains(station.streamUrl)) }
        }
    }

    private fun playStation(station: Station) {
        currentStation = station
        refreshRowSelection()
        updateFavoriteIndicator()
        addRecent(station)
        showNowPlaying(station.name, station.location.ifBlank { "Connecting to live stream…" })
        status.text = "CONNECTING TO STATION…"
        setPlaybackIcon(false)
        val intent = Intent(this, RadioPlaybackService::class.java)
            .setAction(RadioPlaybackService.ACTION_PLAY)
            .putExtra(RadioPlaybackService.EXTRA_NAME, station.name)
            .putExtra(RadioPlaybackService.EXTRA_URL, station.streamUrl)
            .putExtra(RadioPlaybackService.EXTRA_LOCATION, station.location)
        station.fallbackUrl?.let { intent.putExtra(RadioPlaybackService.EXTRA_FALLBACK, it) }
        startPlaybackService(intent)
    }

    private fun togglePlayback() {
        if (currentStation == null && playbackService?.isActive != true) return
        startService(Intent(this, RadioPlaybackService::class.java).setAction(RadioPlaybackService.ACTION_TOGGLE))
    }

    private fun stopPlayback() {
        startService(Intent(this, RadioPlaybackService::class.java).setAction(RadioPlaybackService.ACTION_STOP))
        currentStation = null
        refreshRowSelection()
        updateFavoriteIndicator()
        setPlaybackIcon(false)
        showNowPlaying("Choose a station", "Live radio")
        status.text = "READY TO TUNE IN"
    }

    private fun startPlaybackService(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
    }

    private fun applyPlaybackState(intent: Intent) {
        val active = intent.getBooleanExtra("is_active", false)
        val playing = intent.getBooleanExtra("is_playing", false)
        val name = intent.getStringExtra(RadioPlaybackService.EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: "Choose a station"
        val location = intent.getStringExtra(RadioPlaybackService.EXTRA_LOCATION)?.takeIf { it.isNotBlank() } ?: "Live radio"
        val streamUrl = intent.getStringExtra(RadioPlaybackService.EXTRA_URL)?.takeIf { it.isNotBlank() }
        val playbackStatus = intent.getStringExtra("playback_status")?.takeIf { it.isNotBlank() } ?: "READY"
        val nowPlayingMeta = intent.getStringExtra(RadioPlaybackService.EXTRA_METADATA)?.takeIf { it.isNotBlank() }
        val sleepRemainingMs = intent.getLongExtra(RadioPlaybackService.EXTRA_SLEEP_REMAINING_MS, 0L)
        syncSleepTimer(sleepRemainingMs)
        if (active) {
            if (streamUrl != null && currentStation?.streamUrl != streamUrl) {
                currentStation = Station(name, streamUrl, null, location, "")
            }
            showNowPlaying(name, nowPlayingMeta ?: location)
            status.text = if (playbackStatus == "ON AIR") "ON AIR · ${name.uppercase()}" else "${playbackStatus.uppercase()} · ${name.uppercase()}"
            setPlaybackIcon(playing)
            refreshRowSelection()
            updateFavoriteIndicator()
        } else {
            currentStation = null
            refreshRowSelection()
            updateFavoriteIndicator()
            showNowPlaying("Choose a station", "Live radio")
            status.text = "READY TO TUNE IN"
            setPlaybackIcon(false)
        }
    }

    private fun syncSleepTimer(remainingMs: Long) {
        sleepTimerEndMs = if (remainingMs > 0L) System.currentTimeMillis() + remainingMs else 0L
        updateSleepTimerLabel()
    }

    private fun setPlaybackIcon(playing: Boolean) {
        toggleButton.setImageDrawable(PlaybackIcon(playing, Color.rgb(23, 26, 18)))
        toggleButton.contentDescription = if (playing) "Pause station" else "Play station"
    }

    private class PlaybackIcon(private val playing: Boolean, color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(b.width() / 24f, b.height() / 24f)
            if (playing) {
                canvas.drawRect(6f, 4f, 10f, 20f, paint)
                canvas.drawRect(14f, 4f, 18f, 20f, paint)
            } else {
                val triangle = Path().apply {
                    moveTo(7f, 4f)
                    lineTo(19f, 12f)
                    lineTo(7f, 20f)
                    close()
                }
                canvas.drawPath(triangle, paint)
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android graphics API")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = 24
        override fun getIntrinsicHeight(): Int = 24
    }

    private class StopIcon(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(b.width() / 24f, b.height() / 24f)
            canvas.drawRect(6f, 6f, 18f, 18f, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android graphics API")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = 24
        override fun getIntrinsicHeight(): Int = 24
    }

    private class StarIcon(private val filled: Boolean, color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = if (filled) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            strokeWidth = 1.4f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(b.width() / 24f, b.height() / 24f)
            val path = Path().apply {
                moveTo(12f, 3.2f)
                lineTo(14.9f, 8.7f)
                lineTo(21f, 9.4f)
                lineTo(16.5f, 13.8f)
                lineTo(17.8f, 19.8f)
                lineTo(12f, 16.3f)
                lineTo(6.2f, 19.8f)
                lineTo(7.5f, 13.8f)
                lineTo(3f, 9.4f)
                lineTo(9.1f, 8.7f)
                close()
            }
            canvas.drawPath(path, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android graphics API")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = 24
        override fun getIntrinsicHeight(): Int = 24
    }

    private class SleepTimerIcon(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 1.1f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(b.width() / 24f, b.height() / 24f)

            val moon = Path().apply { addCircle(10f, 12f, 6.8f, Path.Direction.CW) }
            val cut = Path().apply { addCircle(13.2f, 9.2f, 5.8f, Path.Direction.CW) }
            val crescent = Path()
            if (Build.VERSION.SDK_INT >= 19) {
                crescent.op(moon, cut, Path.Op.DIFFERENCE)
            } else {
                crescent.addPath(moon)
            }
            canvas.drawPath(crescent, paint)

            fun drawZ(x: Float, y: Float, s: Float) {
                val z = Path().apply {
                    moveTo(x, y)
                    lineTo(x + s, y)
                    lineTo(x, y + s)
                    lineTo(x + s, y + s)
                }
                canvas.drawPath(z, stroke)
            }
            drawZ(15.5f, 3.0f, 3.2f)
            drawZ(18.6f, 6.4f, 2.4f)
            drawZ(20.8f, 9.4f, 1.8f)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; stroke.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            stroke.colorFilter = colorFilter
            invalidateSelf()
        }
        @Deprecated("Deprecated in Android graphics API")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = 24
        override fun getIntrinsicHeight(): Int = 24
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun setFocusOutline(view: View, baseColor: Int, radius: Int) {
        view.background = rounded(baseColor, radius)
        view.onFocusChangeListener = View.OnFocusChangeListener { focusedView, focused ->
            setOutline(focusedView, focused, baseColor, radius)
        }
    }

    private fun applyRowStyle(row: LinearLayout, baseColor: Int, radius: Int) {
        val copy = row.getChildAt(1) as? LinearLayout
        val title = copy?.getChildAt(0) as? TextView
        val subtitle = copy?.getChildAt(1) as? TextView
        fun updateText(focused: Boolean) {
            title?.let { setBounceScroll(it, focused) }
            subtitle?.let {
                it.setTextColor(if (focused) ink else muted)
                setMarqueeScroll(it, focused)
            }
        }
        setOutline(row, row.isFocused, baseColor, radius)
        updateText(row.isFocused)
        row.onFocusChangeListener = View.OnFocusChangeListener { focusedView, focused ->
            setOutline(focusedView, focused, baseColor, radius)
            updateText(focused)
        }
    }

    private fun setOutline(view: View, focused: Boolean, baseColor: Int, radius: Int) {
        view.background = rounded(baseColor, radius).apply {
            if (focused) setStroke(dp(2), if (baseColor == lime) Color.rgb(16, 18, 15) else lime)
        }
    }

    private val bounceAnimators = mutableMapOf<TextView, android.animation.ValueAnimator>()

    private fun clearStationBounce() {
        val iterator = bounceAnimators.entries.iterator()
        while (iterator.hasNext()) {
            val (view, animator) = iterator.next()
            if (view !== nowPlaying && view !== nowDetail) {
                animator.cancel()
                iterator.remove()
            }
        }
    }

    private fun showNowPlaying(name: String, detail: String) {
        nowPlaying.text = name
        nowDetail.text = detail
        setBounceScroll(nowPlaying, true)
        setMarqueeScroll(nowDetail, true)
    }

    private fun setBounceScroll(textView: TextView, enabled: Boolean) {
        bounceAnimators.remove(textView)?.cancel()
        textView.scrollTo(0, 0)
        textView.isSelected = false
        if (!enabled) {
            textView.ellipsize = android.text.TextUtils.TruncateAt.END
            return
        }
        textView.post {
            val text = textView.text?.toString().orEmpty()
            if (text.isEmpty()) return@post
            val available = textView.width - textView.paddingLeft - textView.paddingRight
            if (available <= 0) return@post
            val textWidth = textView.paint.measureText(text).toInt()
            val overflow = textWidth - available
            if (overflow <= 4) {
                textView.ellipsize = android.text.TextUtils.TruncateAt.END
                return@post
            }
            textView.ellipsize = null
            val duration = (overflow * 120L).coerceIn(5000L, 20000L)
            val animator = android.animation.ValueAnimator.ofInt(0, overflow)
            animator.duration = duration
            animator.startDelay = 1200
            animator.repeatCount = android.animation.ValueAnimator.INFINITE
            animator.repeatMode = android.animation.ValueAnimator.REVERSE
            animator.addUpdateListener { textView.scrollX = it.animatedValue as Int }
            bounceAnimators[textView] = animator
            animator.start()
        }
    }

    private fun setMarqueeScroll(textView: TextView, enabled: Boolean) {
        bounceAnimators.remove(textView)?.cancel()
        textView.scrollTo(0, 0)
        textView.setSingleLine(true)
        if (enabled) {
            textView.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            textView.marqueeRepeatLimit = -1
            textView.isSelected = true
        } else {
            textView.ellipsize = android.text.TextUtils.TruncateAt.END
            textView.marqueeRepeatLimit = 0
            textView.isSelected = false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun navigationBarHeightPx(): Int {
        if (resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT) return 0
        val heightRes = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        val showRes = resources.getIdentifier("config_showNavigationBar", "bool", "android")
        if (heightRes <= 0 || showRes <= 0 || !resources.getBoolean(showRes)) return 0
        return resources.getDimensionPixelSize(heightRes)
    }

    override fun onBackPressed() {
        val sourceRow = findViewById<View>(R.id.country_box)
        val searchRow = findViewById<View>(R.id.country_row)
        if (sourceRow.visibility == View.VISIBLE || searchRow.visibility == View.VISIBLE) {
            if (::searchField.isInitialized) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(searchField.windowToken, 0)
            }
            sourceRow.visibility = View.GONE
            searchRow.visibility = View.GONE
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        keyHandler.removeCallbacks(t9Finalize)
        keyHandler.removeCallbacks(sleepTimerTick)
        bounceAnimators.values.forEach { it.cancel() }
        bounceAnimators.clear()
        worker.shutdownNow()
        super.onDestroy()
    }

    private data class Station(val name: String, val streamUrl: String, val fallbackUrl: String?, val location: String, val tags: String)
    private data class Country(val name: String, val code: String, val stationCount: Int)
    private data class IpLocation(val code: String, val name: String, val lat: Double? = null, val lon: Double? = null)
}
