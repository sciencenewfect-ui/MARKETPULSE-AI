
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
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore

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
    var loading by remember { mutableStateOf(false) }
    var profileReady by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("inactive") }
    var plan by remember { mutableStateOf("none") }
    var message by remember { mutableStateOf("") }

    val primary = Color(0xFF55D6BE)
    val background = Color(0xFF0B1220)

    DisposableEffect(auth) {
        val listener = FirebaseAuth.AuthStateListener {
            user = it.currentUser
            profileReady = false
            message = ""
        }

        auth.addAuthStateListener(listener)

        onDispose {
            auth.removeAuthStateListener(listener)
        }
    }

    LaunchedEffect(user?.uid) {
        val currentUser = user ?: return@LaunchedEffect

        loading = true
        profileReady = false

        val document = db.collection("users")
            .document(currentUser.uid)

        document.get()
            .addOnSuccessListener { snapshot ->

                if (snapshot.exists()) {
                    status = snapshot.getString("subscriptionStatus")
                        ?: "inactive"

                    plan = snapshot.getString("plan")
                        ?: "none"

                    profileReady = true
                    loading = false

                } else {
                    val initialData = mapOf(
                        "subscriptionStatus" to "inactive",
                        "plan" to "none"
                    )

                    document.set(initialData)
                        .addOnSuccessListener {
                            status = "inactive"
                            plan = "none"
                            profileReady = true
                            loading = false
                        }
                        .addOnFailureListener { error ->
                            message = "Profile creation failed: ${error.message}"
                            loading = false
                        }
                }
            }
            .addOnFailureListener { error ->
                message = "Profile loading failed: ${error.message}"
                loading = false
            }
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = primary,
            background = background,
            surface = Color(0xFF111C2E),
            onBackground = Color.White,
            onSurface = Color.White
        )
    ) {
        if (user != null && profileReady) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography.titleLarge,
                        color = primary
                    )

                    TextButton(
                        onClick = {
                            auth.signOut()
                            profileReady = false
                        }
                    ) {
                        Text("Logout")
                    }
                }

                onAuthenticated(
                    user!!.uid,
                    user!!.email ?: "",
                    status,
                    plan
                )
            }

        } else {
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
                    style = MaterialTheme.typography.titleLarge
                )

                Spacer(Modifier.height(18.dp))

                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email Address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(16.dp))

                Button(
                    onClick = {
                        if (email.isBlank() ||
                            password.length < 6
                        ) {
                            message = "Enter a valid email and password (minimum 6 characters)."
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
                                    message = result.exception?.localizedMessage
                                        ?: "Authentication failed."
                                }
                            }
                        }
                    },
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (isSignup) "Create Account"
                        else "Login"
                    )
                }

                TextButton(
                    onClick = {
                        isSignup = !isSignup
                        message = ""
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
                            message = "Enter your email address first."
                        } else {
                            loading = true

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
                    Text("Please wait...")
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

            Button(onClick = { auth.signOut() }) {
                Text("Logout")
            }
        }
    }
}
