package app.omnitv

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.math.min
import kotlin.random.Random

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object ErrorClassifier {
    fun isRecoverableNetwork(t: Throwable): Boolean {
        if (t is PlaybackException) {
            return when (t.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> true
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
                    val cause = t.cause
                    if (cause is HttpDataSource.InvalidResponseCodeException) {
                        isTemporaryHttp(cause.responseCode)
                    } else {
                        false
                    }
                }
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> false
                else -> isRecoverableCause(t.cause)
            }
        }
        return isRecoverableCause(t)
    }

    private fun isRecoverableCause(t: Throwable?): Boolean {
        var cur = t
        while (cur != null) {
            when (cur) {
                is SSLHandshakeException,
                is SSLPeerUnverifiedException -> return false
                is HttpDataSource.InvalidResponseCodeException -> return isTemporaryHttp(cur.responseCode)
                is SocketTimeoutException,
                is ConnectException,
                is UnknownHostException -> return true
            }
            cur = cur.cause
        }
        return t is IOException
    }

    fun extractRetryAfterMs(t: Throwable): Long? {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is HttpDataSource.InvalidResponseCodeException) {
                val header = cur.headerFields["Retry-After"]?.firstOrNull()
                    ?: cur.headerFields["retry-after"]?.firstOrNull()
                val seconds = header?.trim()?.toLongOrNull()
                if (seconds != null && seconds > 0) {
                    return (seconds * 1000L).coerceAtMost(30_000L)
                }
            }
            cur = cur.cause
        }
        return null
    }

    fun describeError(t: Throwable): String {
        if (t is PlaybackException) {
            val cause = t.cause
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                return when (cause.responseCode) {
                    401, 403 -> "Access denied (HTTP ${cause.responseCode})"
                    404 -> "Stream not found (HTTP 404)"
                    in 500..599 -> "Server error (HTTP ${cause.responseCode})"
                    else -> "HTTP error ${cause.responseCode}"
                }
            }
            return when (t.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Network connection failed"
                PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "Cleartext HTTP not permitted"
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> "Stream format invalid or corrupted"
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "Unsupported video/audio codec on this device"
                else -> "Playback error (${t.errorCodeName})"
            }
        }
        return t.message ?: "Playback error"
    }

    fun isPermanentHttp(code: Int): Boolean = code in 400..499 && code != 408 && code != 429
    fun isTemporaryHttp(code: Int): Boolean = code in 500..599 || code == 408 || code == 429
}

class RetryScheduler(
    private val scope: CoroutineScope,
    private val maxDelayMs: Long = 12000,
    private val initialDelayMs: Long = 800,
    private val maxAttempts: Int = 5
) {
    private var attempt = 0
    private var job: Job? = null
    @Volatile
    private var isCancelled = false

    val isActive: Boolean
        get() = job?.isActive == true && !isCancelled

    fun schedule(
        retryAfterMs: Long? = null,
        onExhausted: (() -> Unit)? = null,
        action: suspend () -> Unit
    ) {
        cancel()
        if (attempt >= maxAttempts) {
            onExhausted?.invoke()
            return
        }
        isCancelled = false
        job = scope.launch {
            while (!isCancelled && attempt < maxAttempts) {
                val exponential = initialDelayMs * (1L shl min(attempt, 4))
                val baseDelay = retryAfterMs ?: min(exponential, maxDelayMs)
                val jitter = Random.nextLong(0, 300)
                delay(baseDelay + jitter)
                if (isCancelled) break
                attempt++
                try {
                    action()
                } catch (_: Exception) {}
                // Single-shot per schedule() call; next error re-schedules if needed
                break
            }
            if (!isCancelled && attempt >= maxAttempts) {
                onExhausted?.invoke()
            }
        }
    }

    fun markSuccess() {
        attempt = 0
        cancel()
    }

    fun cancel() {
        isCancelled = true
        job?.cancel()
        job = null
    }

    fun resetAttempt() {
        attempt = 0
    }
}

class ConnectivityMonitor(private val context: Context) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _isConnected = MutableStateFlow(checkInitialConnectivity())
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _networkType = MutableStateFlow(getNetworkTypeName())
    val networkType: StateFlow<String> = _networkType.asStateFlow()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun checkInitialConnectivity(): Boolean {
        val cm = connectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun getNetworkTypeName(): String {
        val cm = connectivityManager ?: return "UNKNOWN"
        val active = cm.activeNetwork ?: return "NONE"
        val caps = cm.getNetworkCapabilities(active) ?: return "NONE"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "OTHER"
        }
    }

    fun start(onNetworkRestored: (() -> Unit)? = null) {
        val cm = connectivityManager ?: return
        val builder = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val wasDisconnected = !_isConnected.value
                _isConnected.value = true
                _networkType.value = getNetworkTypeName()
                if (wasDisconnected) {
                    onNetworkRestored?.invoke()
                }
            }

            override fun onLost(network: Network) {
                _isConnected.value = checkInitialConnectivity()
                _networkType.value = getNetworkTypeName()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                _isConnected.value = hasInternet && isValidated
                _networkType.value = getNetworkTypeName()
            }
        }
        networkCallback = callback
        try {
            cm.registerNetworkCallback(builder.build(), callback)
        } catch (_: Exception) {
            // Fallback: leave default connected state
        }
    }

    fun stop() {
        networkCallback?.let {
            try {
                connectivityManager?.unregisterNetworkCallback(it)
            } catch (_: Exception) {}
            networkCallback = null
        }
    }
}
