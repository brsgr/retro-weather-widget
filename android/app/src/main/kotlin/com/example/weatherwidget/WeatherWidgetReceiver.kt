package com.example.weatherwidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class WeatherWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray
    ) {
        Log.d(
                TAG,
                "onUpdate called for ${appWidgetIds.size} widgets - fetching weather automatically"
        )

        // Fetch weather for all widgets automatically
        fetchAndUpdateWeather(context, appWidgetManager, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_CLICK) {
            handleWidgetClick(context, intent)
        }
    }

    private fun handleWidgetClick(context: Context, intent: Intent) {
        // Launch Google Weather first so the user's tap feels instant; the
        // refresh happens in the background.
        val location = if (intent.hasExtra(EXTRA_LATITUDE) && intent.hasExtra(EXTRA_LONGITUDE)) {
            Coordinates(
                    intent.getDoubleExtra(EXTRA_LATITUDE, 0.0),
                    intent.getDoubleExtra(EXTRA_LONGITUDE, 0.0)
            )
        } else {
            null
        }

        try {
            context.startActivity(buildGoogleWeatherIntent(location))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch Google Weather", e)
        }

        val appWidgetManager = AppWidgetManager.getInstance(context)
        val componentName = ComponentName(context, WeatherWidgetReceiver::class.java)
        val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
        if (appWidgetIds.isNotEmpty()) {
            Log.d(TAG, "Widget tapped - triggering hard refresh using saved location")
            fetchAndUpdateWeather(
                    context,
                    appWidgetManager,
                    appWidgetIds,
                    useSavedLocationOnly = true
            )
        }
    }

    private fun fetchAndUpdateWeather(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            useSavedLocationOnly: Boolean = false
    ) {
        CoroutineScope(Dispatchers.Main).launch {
            // First, try to get saved location (set by user in app)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val autoUpdateLocation = prefs.getBoolean(PREF_AUTO_UPDATE_LOCATION, false)
            val savedLat = prefs.getFloat(PREF_LAST_LAT, Float.NaN)
            val savedLon = prefs.getFloat(PREF_LAST_LON, Float.NaN)

            var location: Coordinates? = null

            // If auto-update location is enabled, always try GPS first (unless
            // the caller asked us to stick to the saved location, e.g. on tap).
            if (!useSavedLocationOnly && autoUpdateLocation) {
                location = LocationService.getCurrentLocation(context)
                if (location != null) {
                    Log.d(TAG, "Auto-update: got GPS location: ${location.latitude}, ${location.longitude}")
                    saveLocation(context, location)
                } else {
                    Log.d(TAG, "Auto-update: GPS failed, falling back to saved location")
                }
            }

            // Fall back to saved location if we don't have one yet
            if (location == null && !savedLat.isNaN() && !savedLon.isNaN()) {
                location = Coordinates(savedLat.toDouble(), savedLon.toDouble())
                Log.d(TAG, "Using saved location: ${location.latitude}, ${location.longitude}")
            } else if (location == null && !useSavedLocationOnly) {
                // No saved location either, try GPS as last resort
                location = LocationService.getCurrentLocation(context)
                if (location != null) {
                    Log.d(TAG, "Got GPS location: ${location.latitude}, ${location.longitude}")
                    saveLocation(context, location)
                }
            }

            if (location == null) {
                Log.e(TAG, "Failed to get location")
                // Update widgets with error message
                for (appWidgetId in appWidgetIds) {
                    updateWidgetWithError(context, appWidgetManager, appWidgetId, "No location")
                }
                return@launch
            }

            val weatherData = WeatherService.fetchWeather(location.latitude, location.longitude)

            if (weatherData != null) {
                Log.d(
                        TAG,
                        "Weather fetched: ${weatherData.temperature}°F, ${WeatherService.getWeatherDescription(weatherData.weatherCode)}"
                )

                // Cache the weather data for offline fallback
                saveWeatherData(context, weatherData)

                // Update all widgets
                for (appWidgetId in appWidgetIds) {
                    updateWidgetWithWeather(
                            context,
                            appWidgetManager,
                            appWidgetId,
                            weatherData,
                            location
                    )
                }
            } else {
                Log.e(TAG, "Failed to fetch weather")

                // Try to use cached weather data instead of showing error
                val cachedWeather = getCachedWeatherData(context)
                if (cachedWeather != null) {
                    Log.d(TAG, "Using cached weather data: ${cachedWeather.temperature}°F")
                    for (appWidgetId in appWidgetIds) {
                        updateWidgetWithWeather(
                                context,
                                appWidgetManager,
                                appWidgetId,
                                cachedWeather,
                                location,
                                showWarning = true
                        )
                    }
                } else {
                    // No cached data available, show error
                    for (appWidgetId in appWidgetIds) {
                        updateWidgetWithError(context, appWidgetManager, appWidgetId, "Weather error")
                    }
                }

                // Whether or not we had cached data, schedule a one-shot retry
                // that fires as soon as the network reconnects. Without this,
                // the warning sign can stay stuck on the widget until the next
                // 30-minute poll even after the device is back online.
                scheduleReconnectWork(context)
            }
        }
    }

    fun updateAllWidgets(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            weatherData: WeatherData,
            location: Coordinates,
            showWarning: Boolean = false
    ) {
        for (appWidgetId in appWidgetIds) {
            updateWidgetWithWeather(context, appWidgetManager, appWidgetId, weatherData, location, showWarning)
        }
    }

    private fun updateWidgetWithWeather(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            weatherData: WeatherData,
            location: Coordinates,
            showWarning: Boolean = false
    ) {
        val views = RemoteViews(context.packageName, R.layout.weather_widget)

        // Create bitmaps with custom font
        val tempText = "${weatherData.temperature.toInt()}°F"
        val conditionsText = WeatherService.getWeatherDescription(weatherData.weatherCode)

        val tempBitmap =
                TextBitmapHelper.createTextBitmap(
                        context,
                        tempText,
                        72f, // 24sp * 3 (approx dp to px)
                        android.graphics.Color.WHITE
                )

        val conditionsBitmap =
                TextBitmapHelper.createTextBitmap(
                        context,
                        conditionsText,
                        36f, // 12sp * 3 (approx dp to px)
                        android.graphics.Color.WHITE
                )

        views.setImageViewBitmap(R.id.temperature_text, tempBitmap)
        views.setImageViewBitmap(R.id.conditions_text, conditionsBitmap)

        // Show or hide the warning icon
        if (showWarning) {
            val warningBitmap = TextBitmapHelper.createWarningBitmap(48)
            views.setImageViewBitmap(R.id.warning_icon, warningBitmap)
            views.setViewVisibility(R.id.warning_icon, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.warning_icon, View.GONE)
        }

        views.setOnClickPendingIntent(
                R.id.widget_container,
                createWidgetClickIntent(context, appWidgetId, location)
        )

        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    private fun updateWidgetWithError(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            errorMessage: String
    ) {
        val views = RemoteViews(context.packageName, R.layout.weather_widget)

        // Create error bitmaps with custom font
        val errorBitmap =
                TextBitmapHelper.createTextBitmap(
                        context,
                        "Error",
                        72f,
                        android.graphics.Color.WHITE
                )

        val messageBitmap =
                TextBitmapHelper.createTextBitmap(
                        context,
                        errorMessage,
                        36f,
                        android.graphics.Color.WHITE
                )

        views.setImageViewBitmap(R.id.temperature_text, errorBitmap)
        views.setImageViewBitmap(R.id.conditions_text, messageBitmap)
        views.setViewVisibility(R.id.warning_icon, View.GONE)

        // Try to get saved location, or use default
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lat = prefs.getFloat(PREF_LAST_LAT, 0f).toDouble()
        val lon = prefs.getFloat(PREF_LAST_LON, 0f).toDouble()

        val location =
                if (lat != 0.0 && lon != 0.0) {
                    Coordinates(lat, lon)
                } else {
                    null
                }

        views.setOnClickPendingIntent(
                R.id.widget_container,
                createWidgetClickIntent(context, appWidgetId, location)
        )

        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    private fun createWidgetClickIntent(
            context: Context,
            appWidgetId: Int,
            location: Coordinates?
    ): PendingIntent {
        val intent = Intent(context, WeatherWidgetReceiver::class.java).apply {
            action = ACTION_WIDGET_CLICK
            location?.let {
                putExtra(EXTRA_LATITUDE, it.latitude)
                putExtra(EXTRA_LONGITUDE, it.longitude)
            }
        }
        // Use the widget id as the request code so each widget instance gets a
        // distinct PendingIntent (otherwise FLAG_UPDATE_CURRENT would clobber
        // extras across instances).
        return PendingIntent.getBroadcast(
                context,
                appWidgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildGoogleWeatherIntent(location: Coordinates?): Intent {
        return Intent().apply {
            component =
                    ComponentName(
                            "com.google.android.googlequicksearchbox",
                            "com.google.android.apps.search.weather.WeatherExportedActivity"
                    )
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            location?.let {
                putExtra("latitude", it.latitude)
                putExtra("longitude", it.longitude)
            }
        }
    }

    private fun scheduleReconnectWork(context: Context) {
        val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
        val reconnectWork = OneTimeWorkRequestBuilder<WeatherUpdateWorker>()
                .setConstraints(constraints)
                .build()
        WorkManager.getInstance(context)
                .enqueueUniqueWork(
                        RECONNECT_WORK_NAME,
                        ExistingWorkPolicy.REPLACE,
                        reconnectWork
                )
        Log.d(TAG, "Scheduled reconnect work for when network is available")
    }

    private fun saveLocation(context: Context, location: Coordinates) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putFloat(PREF_LAST_LAT, location.latitude.toFloat())
            putFloat(PREF_LAST_LON, location.longitude.toFloat())
            apply()
        }
    }

    private fun saveWeatherData(context: Context, weatherData: WeatherData) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putFloat(PREF_CACHED_TEMP, weatherData.temperature.toFloat())
            putInt(PREF_CACHED_WEATHER_CODE, weatherData.weatherCode)
            apply()
        }
    }

    private fun getCachedWeatherData(context: Context): WeatherData? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val temp = prefs.getFloat(PREF_CACHED_TEMP, Float.NaN)
        val code = prefs.getInt(PREF_CACHED_WEATHER_CODE, -1)
        return if (!temp.isNaN() && code != -1) {
            WeatherData(temp.toDouble(), code)
        } else {
            null
        }
    }

    companion object {
        private const val TAG = "WeatherWidget"
        private const val PREFS_NAME = "WeatherWidgetPrefs"
        private const val PREF_LAST_LAT = "last_latitude"
        private const val PREF_LAST_LON = "last_longitude"
        private const val PREF_AUTO_UPDATE_LOCATION = "auto_update_location"
        private const val PREF_CACHED_TEMP = "cached_temperature"
        private const val PREF_CACHED_WEATHER_CODE = "cached_weather_code"

        // Must match the action declared in AndroidManifest.xml's intent-filter
        // for this receiver.
        private const val ACTION_WIDGET_CLICK = "com.example.weatherwidget.WIDGET_CLICKED"
        private const val EXTRA_LATITUDE = "latitude"
        private const val EXTRA_LONGITUDE = "longitude"

        // Must match WeatherUpdateWorker.RECONNECT_WORK_NAME so the two
        // schedulers de-duplicate against the same unique-work slot.
        private const val RECONNECT_WORK_NAME = "weather_reconnect_work"
    }
}
