package com.linkcrm.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : ComponentActivity() {

    private lateinit var repository: TrackerRepository
    private lateinit var connectivityManager: ConnectivityManager

    private val foregroundNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            lifecycleScope.launch {
                repository.handleReconnectIfPendingEnd()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = TrackerRepository.getInstance(this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        lifecycleScope.launch {
            repository.checkExistingSession()
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                    Column {
                        TextButton(onClick = {
                            startActivity(Intent(this@MainActivity, WorkspaceActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                            finish()
                        }) { Text("CRM workspace") }
                        LinkCrmApp(repository = repository)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        runCatching { connectivityManager.registerDefaultNetworkCallback(foregroundNetworkCallback) }
    }

    override fun onStop() {
        runCatching { connectivityManager.unregisterNetworkCallback(foregroundNetworkCallback) }
        super.onStop()
    }
}

@Composable
private fun LinkCrmApp(repository: TrackerRepository) {
    val state by repository.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    if (!state.isSignedIn) {
        LoginScreen(
            state = state,
            onSignIn = { url, workspace, email, password, code ->
                scope.launch { repository.login(url, workspace, email, password, code) }
            }
        )
    } else {
        TrackerScreen(
            state = state,
            onStartShift = {
                scope.launch {
                    val lastLoc = fetchLastKnownLocationIfPermitted(context)
                    if (repository.startShift(lastLoc)) {
                        LocationTrackingService.startFromForegroundActivity(context)
                    }
                }
            },
            onResumeTracking = {
                scope.launch {
                    if (repository.prepareResumeTracking()) {
                        LocationTrackingService.startFromForegroundActivity(context)
                    }
                }
            },
            onEndShift = {
                scope.launch {
                    val lastLoc = fetchLastKnownLocationIfPermitted(context)
                    repository.endShiftImmediately(lastLoc)
                }
            },
            onRefresh = {
                scope.launch { repository.reconcileShiftState() }
            },
            onLogout = {
                scope.launch { repository.logout() }
            },
            onPermissionDenied = { repository.reportPermissionDenied() }
        )
    }
}

@Composable
private fun LoginScreen(
    state: TrackerUiState,
    onSignIn: (String, String, String, String, String?) -> Unit
) {
    var serverUrl by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
    var workspace by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var mfaCode by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Image(painterResource(R.drawable.linkcrm_logo), contentDescription = null, modifier = Modifier.size(56.dp))
        Text("LinkCRM Field Tracker", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
        Text("Sign in with your LinkCRM employee credentials.", style = MaterialTheme.typography.bodyMedium)

        OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text("LinkCRM HTTPS Server URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = workspace,
            onValueChange = { workspace = it },
            label = { Text("Workspace ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text("Email") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (state.mfaRequired) {
            OutlinedTextField(
                value = mfaCode,
                onValueChange = { if (it.length <= 6) mfaCode = it },
                label = { Text("6-Digit Authenticator Code") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        state.errorMessage?.let { err ->
            Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Button(
            onClick = { onSignIn(serverUrl, workspace, email, password, mfaCode.ifBlank { null }) },
            enabled = !state.isBusy && workspace.isNotBlank() && email.isNotBlank() && password.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (state.isBusy) "Signing in..." else "Sign In")
        }
    }
}

@Composable
private fun TrackerScreen(
    state: TrackerUiState,
    onStartShift: () -> Unit,
    onResumeTracking: () -> Unit,
    onEndShift: () -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    onPermissionDenied: () -> Unit
) {
    val context = LocalContext.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val hasLocation = (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) ||
            (grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true)
        if (hasLocation) {
            pendingAction?.invoke()
        } else {
            onPermissionDenied()
        }
        pendingAction = null
    }

    fun runWithLocationPermission(action: () -> Unit) {
        val hasLocation = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        if (hasLocation) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(requiredPermissions)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("LinkCRM Tracker", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    text = listOfNotNull(state.employeeName, state.employeeRole).joinToString(" • "),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            TextButton(onClick = onLogout) { Text("Sign Out") }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Tracking Status", style = MaterialTheme.typography.labelLarge)
                Text(
                    text = state.status.name.replace('_', ' '),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                state.activeShift?.let { shift ->
                    Text("Shift: ${shift.dateIst ?: "Active"} (Started ${shift.startedAt ?: "—"})")
                }
                Text("Last successful upload: ${state.lastUploadAt ?: "None yet"}")
                Text("Server: ${state.serverUrl}", style = MaterialTheme.typography.bodySmall)
            }
        }

        state.statusBanner?.let { banner ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Text(banner, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }

        state.errorMessage?.let { err ->
            Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        val hasActiveShift = state.activeShift != null
        val isPendingEnd = state.pendingEndShiftId != null

        Button(
            onClick = { runWithLocationPermission(onStartShift) },
            enabled = !state.isBusy && !hasActiveShift && !isPendingEnd,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Start Shift")
        }

        OutlinedButton(
            onClick = { runWithLocationPermission(onResumeTracking) },
            enabled = !state.isBusy && hasActiveShift && !state.isCollecting && !isPendingEnd,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Resume Tracking")
        }

        Button(
            onClick = onEndShift,
            enabled = !state.isBusy && (hasActiveShift || isPendingEnd),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isPendingEnd) "Retry End Shift" else "End Shift")
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onRefresh, enabled = !state.isBusy) { Text("Refresh Status") }
            TextButton(onClick = {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)
                )
                context.startActivity(intent)
            }) {
                Text("App Permissions")
            }
        }

        Text(
            text = "Location is collected only during an active shift after you tap Start Shift or Resume Tracking. " +
                "If Android force-stops the app, reopen it and tap Resume Tracking. You can always End Shift even without GPS.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@SuppressLint("MissingPermission")
private suspend fun fetchLastKnownLocationIfPermitted(context: Context): Location? {
    val hasLocation = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    if (!hasLocation) return null

    return suspendCancellableCoroutine { cont ->
        LocationServices.getFusedLocationProviderClient(context).lastLocation
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resume(null) }
    }
}
