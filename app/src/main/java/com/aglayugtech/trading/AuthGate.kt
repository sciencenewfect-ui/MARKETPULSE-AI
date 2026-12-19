
package com.aglayugtech.trading

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay

@Composable
fun AuthGate(
    onAuthenticated: @Composable (
        uid: String,
        email: String,
        status: String,
        plan: String
    ) -> Unit
) {
    val auth = remember { FirebaseAuth.getInstance() }
    val db = remember { FirebaseFirestore.getInstance() }

    var user by remember { mutableStateOf(auth.currentUser) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var isSignup by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var profileReady by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("inactive") }
    var plan by remember { mutableStateOf("none") }
    var membershipExpiryMillis by remember { mutableStateOf<Long?>(null) }
    var lifetimeMembership by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var reloadKey by remember { mutableIntStateOf(0) }

    val primary = Color(0xFF55D6BE)
    val background = Color(0xFF0B1220)
    val surface = Color(0xFF111C2E)
    val textColor = Color(0xFFE8EEF8)

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = textColor,
        unfocusedTextColor = textColor,
        disabledTextColor = Color.Gray,
        focusedContainerColor = surface,
        unfocusedContainerColor = surface,
        focusedBorderColor = primary,
        unfocusedBorderColor = Color(0xFF718096),
        focusedLabelColor = primary,
        unfocusedLabelColor = Color.LightGray,
        cursorColor = primary,
        focusedTrailingIconColor = primary,
        unfocusedTrailingIconColor = primary
    )

    DisposableEffect(auth) {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            user = firebaseAuth.currentUser
            profileReady = false
            status = "inactive"
            plan = "none"
            membershipExpiryMillis = null
            lifetimeMembership = false
            message = ""
        }

        auth.addAuthStateListener(listener)

        onDispose {
            auth.removeAuthStateListener(listener)
        }
    }

    DisposableEffect(user?.uid, reloadKey) {
        val currentUser = user

        if (currentUser == null) {
            profileReady = false
            loading = false
            onDispose { }
        } else {
            profileReady = false
            loading = true
            message = ""

            val document = db.collection("users")
                .document(currentUser.uid)

            var syncingEmail = false
            var creatingProfile = false

            val registration = document.addSnapshotListener { snapshot, error ->

                if (error != null) {
                    message = "Profile loading failed: ${error.localizedMessage}"
                    loading = false
                    profileReady = false
                    return@addSnapshotListener
                }

                if (snapshot == null) {
                    message = "Unable to load membership profile."
                    loading = false
                    profileReady = false
                    return@addSnapshotListener
                }

                val accountEmail = currentUser.email ?: ""

                if (snapshot.exists()) {

                    val savedEmail = snapshot.getString("email") ?: ""

                    if (
                        accountEmail.isNotBlank() &&
                        savedEmail != accountEmail &&
                        !syncingEmail
                    ) {
                        syncingEmail = true

                        document.update("email", accountEmail)
                            .addOnCompleteListener { result ->
                                syncingEmail = false

                                if (!result.isSuccessful) {
                                    message =
                                        "Email sync failed: " +
                                            (result.exception?.localizedMessage
                                                ?: "Please retry.")
                                    loading = false
                                    profileReady = false
                                }
                            }

                        return@addSnapshotListener
                    }

                    val savedStatus = snapshot.getString("subscriptionStatus")
                        ?.lowercase() ?: "inactive"
                    plan = snapshot.getString("plan") ?: "none"
                    val lifetime = snapshot.getBoolean("isLifetime") ?: (plan == "lifetime")
                    val expiryMillis = snapshot.getTimestamp("expiresAt")?.toDate()?.time
                    lifetimeMembership = lifetime
                    membershipExpiryMillis = expiryMillis
                    status = if (savedStatus == "active" && !lifetime &&
                        expiryMillis != null && expiryMillis <= System.currentTimeMillis()
                    ) "expired" else savedStatus

                    profileReady = true
                    loading = false
                    message = ""

                } else if (!creatingProfile) {

                    creatingProfile = true

                    val initialData = mapOf(
                        "subscriptionStatus" to "inactive",
                        "plan" to "none",
                        "email" to accountEmail
                    )

                    document.set(initialData)
                        .addOnFailureListener { exception ->
                            message =
                                "Profile creation failed: " +
                                    exception.localizedMessage
                            loading = false
                            profileReady = false
                            creatingProfile = false
                        }
                }
            }

            onDispose {
                registration.remove()
            }
        }
    }

    LaunchedEffect(profileReady, status, membershipExpiryMillis, lifetimeMembership) {
        val expiry = membershipExpiryMillis
        if (profileReady && status.equals("active", ignoreCase = true) &&
            !lifetimeMembership && expiry != null
        ) {
            val remaining = expiry - System.currentTimeMillis()
            if (remaining > 0L) delay(remaining)
            if (System.currentTimeMillis() >= expiry) status = "expired"
        }
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = primary,
            background = background,
            surface = surface,
            onBackground = textColor,
            onSurface = textColor
        )
    ) {
        val currentUser = user

        when {
            currentUser != null && profileReady -> {
                onAuthenticated(
                    currentUser.uid,
                    currentUser.email ?: "",
                    status,
                    plan
                )
            }

            currentUser != null -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography.headlineMedium,
                        color = primary
                    )

                    Spacer(Modifier.height(24.dp))

                    if (loading) {
                        CircularProgressIndicator(color = primary)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Loading your membership...",
                            color = textColor
                        )
                    }

                    if (message.isNotBlank()) {
                        Text(message, color = Color(0xFFFFB86B))
                        Spacer(Modifier.height(12.dp))

                        Button(
                            onClick = {
                                message = ""
                                reloadKey++
                            }
                        ) {
                            Text("Retry")
                        }
                    }

                    Spacer(Modifier.height(20.dp))

                    TextButton(
                        onClick = { auth.signOut() }
                    ) {
                        Text("Logout")
                    }
                }
            }

            else -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography.headlineMedium,
                        color = primary
                    )

                    Text(
                        "LIVE MARKET INTELLIGENCE",
                        color = Color(0xFF7AA7FF)
                    )

                    Spacer(Modifier.height(30.dp))

                    Text(
                        if (isSignup) "CREATE ACCOUNT" else "WELCOME BACK",
                        style = MaterialTheme.typography.titleLarge,
                        color = textColor
                    )

                    Spacer(Modifier.height(18.dp))

                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = { Text("Email Address") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = fieldColors
                    )

                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = if (showPassword) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            TextButton(
                                onClick = {
                                    showPassword = !showPassword
                                }
                            ) {
                                Text(
                                    if (showPassword) "Hide" else "Show",
                                    color = primary
                                )
                            }
                        },
                        colors = fieldColors
                    )

                    Spacer(Modifier.height(16.dp))

                    Button(
                        onClick = {
                            if (
                                email.isBlank() ||
                                !email.contains("@") ||
                                password.length < 6
                            ) {
                                message =
                                    "Enter a valid email and password (minimum 6 characters)."
                            } else {
                                loading = true
                                message = ""

                                val task = if (isSignup) {
                                    auth.createUserWithEmailAndPassword(
                                        email.trim(),
                                        password
                                    )
                                } else {
                                    auth.signInWithEmailAndPassword(
                                        email.trim(),
                                        password
                                    )
                                }

                                task.addOnCompleteListener { result ->
                                    loading = false

                                    if (!result.isSuccessful) {
                                        message =
                                            result.exception?.localizedMessage
                                                ?: "Authentication failed."
                                    }
                                }
                            }
                        },
                        enabled = !loading,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isSignup) "Create Account" else "Login"
                        )
                    }

                    TextButton(
                        onClick = {
                            isSignup = !isSignup
                            message = ""
                            showPassword = false
                        }
                    ) {
                        Text(
                            if (isSignup)
                                "Already have an account? Login"
                            else
                                "New user? Create Account"
                        )
                    }

                    TextButton(
                        onClick = {
                            if (email.isBlank()) {
                                message =
                                    "Enter your email address first."
                            } else {
                                loading = true
                                message = ""

                                auth.sendPasswordResetEmail(email.trim())
                                    .addOnCompleteListener { result ->
                                        loading = false

                                        message = if (result.isSuccessful) {
                                            "Password reset email sent."
                                        } else {
                                            result.exception?.localizedMessage
                                                ?: "Could not send reset email."
                                        }
                                    }
                            }
                        },
                        enabled = !loading
                    ) {
                        Text("Forgot Password?")
                    }

                    if (loading) {
                        CircularProgressIndicator(color = primary)
                        Spacer(Modifier.height(10.dp))
                        Text("Please wait...", color = textColor)
                    }

                    if (message.isNotBlank()) {
                        Text(
                            message,
                            color = Color(0xFFFFB86B)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun InactiveMembershipScreen(
    email: String,
    plan: String
) {
    val auth = FirebaseAuth.getInstance()

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF55D6BE),
            background = Color(0xFF0B1220),
            surface = Color(0xFF111C2E)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                "MARKETPULSE AI",
                style = MaterialTheme.typography.headlineMedium,
                color = Color(0xFF55D6BE)
            )

            Spacer(Modifier.height(25.dp))

            Text("MEMBERSHIP ACCESS")

            Spacer(Modifier.height(12.dp))

            Text("Account: $email")
            Text("Subscription: INACTIVE")
            Text("Current Plan: $plan")

            Spacer(Modifier.height(20.dp))

            Text(
                "Your Trading Dashboard is locked. " +
                    "Your membership will become active after " +
                    "authorized payment verification."
            )

            Spacer(Modifier.height(20.dp))

            Button(
                onClick = { auth.signOut() }
            ) {
                Text("Logout")
            }
        }
    }
}
