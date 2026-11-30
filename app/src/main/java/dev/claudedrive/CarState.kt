package dev.claudedrive

import android.Manifest
import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Live readings: GPS everywhere, vehicle properties only where the car exposes Android Automotive APIs. */
class CarState(context: Context) : LocationListener {
    private val app = context.applicationContext
    private val lm = app.getSystemService(LocationManager::class.java)

    @Volatile
    private var lastLocation: Location? = null
    private var car: Car? = null

    @Volatile
    private var props: CarPropertyManager? = null

    val isAutomotive: Boolean =
        app.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)

    fun start() {
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        ) {
            try {
                val providers = lm.allProviders
                for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                    if (p !in providers) continue
                    lm.getLastKnownLocation(p)?.let { if (lastLocation == null) lastLocation = it }
                    lm.requestLocationUpdates(p, 2000L, 0f, this, Looper.getMainLooper())
                }
            } catch (_: SecurityException) {
            }
        }
        if (isAutomotive && car == null) {
            try {
                car = Car.createCar(app)
                props = car?.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
            } catch (_: Throwable) {
                car = null
                props = null
            }
        }
    }

    fun stop() {
        lm.removeUpdates(this)
        try {
            car?.disconnect()
        } catch (_: Throwable) {
        }
        car = null
        props = null
    }

    override fun onLocationChanged(location: Location) {
        val prev = lastLocation
        val preferNew = prev == null ||
            location.provider == LocationManager.GPS_PROVIDER ||
            prev.provider != LocationManager.GPS_PROVIDER ||
            ageMs(prev) > 10_000
        if (preferNew) lastLocation = location
    }

    // Abstract on API 29; implemented so the framework never hits a missing method.
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    fun location(): Location? = lastLocation?.takeIf { ageMs(it) < 5 * 60_000 }

    val speedKmh: Float?
        get() {
            readFloat(VehiclePropertyIds.PERF_VEHICLE_SPEED)?.let { return abs(it) * 3.6f }
            val loc = lastLocation ?: return null
            if (!loc.hasSpeed() || ageMs(loc) > 15_000) return null
            return loc.speed * 3.6f
        }

    val isMoving: Boolean
        get() = (speedKmh ?: 0f) > 8f

    /** Only readings the car actually returned; an empty map means the car shares none. */
    fun vehicleReadings(): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        val level = readFloat(VehiclePropertyIds.EV_BATTERY_LEVEL)
        val capacity = readFloat(VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY)
        if (level != null && capacity != null && capacity > 0f) {
            out["battery_percent"] = (level / capacity * 100f).roundToInt()
        }
        readFloat(VehiclePropertyIds.RANGE_REMAINING)?.let { out["range_km"] = (it / 1000f).roundToInt() }
        readFloat(VehiclePropertyIds.ENV_OUTSIDE_TEMPERATURE)?.let { out["outside_temp_c"] = round1(it) }
        (read(VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED) as? Boolean)?.let {
            out["charging_cable_connected"] = it
        }
        readFloat(VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE)?.let { mw ->
            if (mw > 0f) out["charging_power_kw"] = round1(mw / 1_000_000f)
        }
        (read(VehiclePropertyIds.GEAR_SELECTION) as? Int)?.let { out["gear"] = gearName(it) }
        return out
    }

    fun placeName(loc: Location): String? {
        if (!Geocoder.isPresent()) return null
        return try {
            @Suppress("DEPRECATION")
            val a = Geocoder(app, Locale.getDefault()).getFromLocation(loc.latitude, loc.longitude, 1)
                ?.firstOrNull() ?: return null
            listOfNotNull(a.thoroughfare, a.locality ?: a.subAdminArea, a.adminArea, a.countryName)
                .distinct()
                .joinToString(", ")
                .ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun read(id: Int): Any? {
        val pm = props ?: return null
        return try {
            pm.getProperty<Any>(id, 0)?.value
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFloat(id: Int): Float? = (read(id) as? Number)?.toFloat()

    private fun gearName(g: Int) = when (g) {
        1 -> "neutral"
        2 -> "reverse"
        4 -> "park"
        8 -> "drive"
        else -> "other"
    }

    private fun round1(f: Float) = (f * 10f).roundToInt() / 10.0

    private fun ageMs(l: Location) =
        (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED
}
