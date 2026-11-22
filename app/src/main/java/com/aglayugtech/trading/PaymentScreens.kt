
package com.aglayugtech.trading

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore

private val PaymentBackground = Color(0xFF0B1220)
private val PaymentSurface = Color(0xFF111C2E)
private val PaymentPrimary = Color(0xFF55D6BE)
private val PaymentSecondary = Color(0xFF7AA7FF)
private val PaymentText = Color(0xFFE8EEF8)
private val PaymentMuted = Color(0xFFAAB6CC)
private val PaymentWarning = Color(0xFFFFC16B)

private val PaymentTheme = darkColorScheme(
    primary = PaymentPrimary,
    secondary = PaymentSecondary,
    background = PaymentBackground,
    surface = PaymentSurface,
    onBackground = PaymentText,
    onSurface = PaymentText,
    primaryContainer = Color(0xFF174B49),
    onPrimaryContainer = PaymentText,
    surfaceVariant = Color(0xFF1B2940),
    onSurfaceVariant = PaymentText
)

private data class MembershipPlan(
    val id: String,
    val title: String,
    val amount: Int,
    val duration: String
)

private val membershipPlans = listOf(
    MembershipPlan("monthly", "MONTHLY", 1499, "1 Month"),
    MembershipPlan("quarterly", "QUARTERLY", 3999, "3 Months"),
    MembershipPlan("yearly", "YEARLY", 11999, "1 Year"),
    MembershipPlan("lifetime", "LIFETIME", 24999, "Lifetime")
)

@Composable
fun PaymentScreen(
    uid: String,
    email: String,
    onBack: () -> Unit
) {
    val db = remember {
        FirebaseFirestore.getInstance()
    }

    var selectedPlan by remember {
        mutableStateOf(membershipPlans.first())
    }

    var utr by remember {
        mutableStateOf("")
    }

    var message by remember {
        mutableStateOf("")
    }

    var submitting by remember {
        mutableStateOf(false)
    }

    var success by remember {
        mutableStateOf(false)
    }

    MaterialTheme(colorScheme = PaymentTheme) {

        Scaffold(
            containerColor = PaymentBackground
        ) { padding ->

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(15.dp)
            ) {

                item {

                    TextButton(onClick = onBack) {
                        Text("← Logout")
                    }

                    Spacer(Modifier.height(8.dp))

                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography.headlineMedium,
                        color = PaymentPrimary,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        "PREMIUM MEMBERSHIP",
                        color = PaymentSecondary,
                        style = MaterialTheme.typography.labelLarge
                    )

                    Spacer(Modifier.height(8.dp))

                    Text(
                        "Choose Your Membership",
                        style = MaterialTheme.typography.titleLarge,
                        color = PaymentText
                    )

                    Text(
                        email,
                        style = MaterialTheme.typography.bodySmall,
                        color = PaymentMuted
                    )
                }

                items(membershipPlans) { plan ->

                    val selected = selectedPlan.id == plan.id

                    Card(
                        onClick = {
                            if (!submitting && !success) {
                                selectedPlan = plan
                                message = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (selected) {
                                Color(0xFF174B49)
                            } else {
                                PaymentSurface
                            }
                        ),
                        border = if (selected) {
                            androidx.compose.foundation.BorderStroke(
                                1.5.dp,
                                PaymentPrimary
                            )
                        } else {
                            null
                        }
                    ) {

                        Column(
                            Modifier.padding(18.dp),
                            verticalArrangement =
                                Arrangement.spacedBy(5.dp)
                        ) {

                            Text(
                                plan.title,
                                color = PaymentText,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleLarge
                            )

                            Text(
                                "₹${plan.amount}",
                                color = PaymentPrimary,
                                style = MaterialTheme.typography.headlineSmall
                            )

                            Text(
                                plan.duration,
                                color = PaymentMuted
                            )

                            if (selected) {
                                Text(
                                    "✓ SELECTED",
                                    color = PaymentPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                item {

                    HorizontalDivider(
                        color = Color(0xFF34445E)
                    )

                    Text(
                        "SCAN QR AND PAY",
                        style = MaterialTheme.typography.titleLarge,
                        color = PaymentPrimary,
                        fontWeight = FontWeight.Bold
                    )

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = PaymentSurface
                        ),
                        shape = RoundedCornerShape(18.dp)
                    ) {

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalAlignment =
                                Alignment.CenterHorizontally
                        ) {

                            Text(
                                "Selected Plan: ${selectedPlan.title}",
                                color = PaymentText
                            )

                            Text(
                                "Amount: ₹${selectedPlan.amount}",
                                color = PaymentPrimary,
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold
                            )

                            Spacer(Modifier.height(14.dp))

                            Image(
                                painter = painterResource(
                                    R.drawable.payment_qr
                                ),
                                contentDescription = "PhonePe payment QR",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(290.dp)
                                    .padding(6.dp)
                            )

                            Text(
                                "Scan using PhonePe or another supported UPI app.",
                                color = PaymentMuted,
                                style = MaterialTheme.typography.bodySmall
                            )

                            Text(
                                "Verify receiver name and amount before paying.",
                                color = PaymentWarning,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                item {

                    Text(
                        "PAYMENT CONFIRMATION",
                        color = PaymentSecondary,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )

                    OutlinedTextField(
                        value = utr,
                        onValueChange = {
                            utr = it.filter { c ->
                                c.isLetterOrDigit()
                            }.take(30)

                            message = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text("UTR / Transaction ID")
                        },
                        placeholder = {
                            Text("Enter your transaction ID")
                        },
                        singleLine = true,
                        enabled = !submitting && !success,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = PaymentText,
                            unfocusedTextColor = PaymentText,
                            focusedBorderColor = PaymentPrimary,
                            unfocusedBorderColor = PaymentMuted,
                            focusedLabelColor = PaymentPrimary,
                            unfocusedLabelColor = PaymentMuted,
                            cursorColor = PaymentPrimary
                        )
                    )

                    Button(
                        onClick = {

                            if (utr.trim().length < 8) {
                                message = "Please enter a valid UTR."
                                return@Button
                            }

                            submitting = true
                            message = ""

                            val request = hashMapOf(
                                "uid" to uid,
                                "email" to email,
                                "plan" to selectedPlan.id,
                                "amount" to selectedPlan.amount,
                                "utr" to utr.trim(),
                                "status" to "pending",
                                "createdAt" to FieldValue.serverTimestamp()
                            )

                            db.collection("paymentRequests")
                                .add(request)
                                .addOnSuccessListener {

                                    submitting = false
                                    success = true
                                    utr = ""

                                    message =
                                        "Payment request submitted successfully. Waiting for Admin verification."
                                }
                                .addOnFailureListener { error ->

                                    submitting = false

                                    message =
                                        "Submission failed: ${error.localizedMessage}"
                                }
                        },
                        enabled = !submitting && !success,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PaymentPrimary,
                            contentColor = Color(0xFF08201D)
                        ),
                        shape = RoundedCornerShape(14.dp)
                    ) {

                        if (submitting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                color = Color(0xFF08201D)
                            )
                        } else {
                            Text(
                                "SUBMIT PAYMENT DETAILS",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (message.isNotBlank()) {

                        Text(
                            message,
                            color = if (success) {
                                PaymentPrimary
                            } else {
                                PaymentWarning
                            }
                        )
                    }

                    Text(
                        "Membership activates only after Admin verifies the payment in the receiving bank account.",
                        color = PaymentMuted,
                        style = MaterialTheme.typography.bodySmall
                    )

                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

private data class PaymentRequest(
    val id: String,
    val uid: String,
    val email: String,
    val plan: String,
    val amount: Long,
    val utr: String
)

@Composable
fun AdminPaymentScreen(
    onBack: () -> Unit
) {

    val db = remember {
        FirebaseFirestore.getInstance()
    }

    var requests by remember {
        mutableStateOf<List<PaymentRequest>>(emptyList())
    }

    var message by remember {
        mutableStateOf("")
    }

    var busyId by remember {
        mutableStateOf<String?>(null)
    }

    DisposableEffect(Unit) {

        val listener = db.collection("paymentRequests")
            .whereEqualTo("status", "pending")
            .addSnapshotListener { snapshot, error ->

                if (error != null) {
                    message = error.localizedMessage
                        ?: "Unable to load payment requests"
                    return@addSnapshotListener
                }

                requests = snapshot?.documents?.mapNotNull { doc ->

                    val uid = doc.getString("uid")
                        ?: return@mapNotNull null

                    PaymentRequest(
                        id = doc.id,
                        uid = uid,
                        email = doc.getString("email") ?: "",
                        plan = doc.getString("plan") ?: "",
                        amount = doc.getLong("amount") ?: 0L,
                        utr = doc.getString("utr") ?: ""
                    )
                } ?: emptyList()
            }

        onDispose {
            listener.remove()
        }
    }

    MaterialTheme(colorScheme = PaymentTheme) {

        Scaffold(
            containerColor = PaymentBackground
        ) { padding ->

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(18.dp)
            ) {

                TextButton(onClick = onBack) {
                    Text("← Logout")
                }

                Text(
                    "MARKETPULSE AI",
                    color = PaymentPrimary,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    "ADMIN PAYMENT CONTROL",
                    color = PaymentSecondary,
                    style = MaterialTheme.typography.labelLarge
                )

                Spacer(Modifier.height(18.dp))

                Text(
                    "PAYMENT REQUESTS",
                    color = PaymentText,
                    style = MaterialTheme.typography.titleLarge
                )

                Text(
                    "Pending: ${requests.size}",
                    color = PaymentPrimary
                )

                if (message.isNotBlank()) {
                    Text(
                        message,
                        color = PaymentWarning
                    )
                }

                if (requests.isEmpty()) {

                    Spacer(Modifier.height(20.dp))

                    Text(
                        "No pending payment requests.",
                        color = PaymentMuted
                    )
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement =
                        Arrangement.spacedBy(12.dp)
                ) {

                    items(
                        requests,
                        key = { it.id }
                    ) { request ->

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = PaymentSurface
                            )
                        ) {

                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement =
                                    Arrangement.spacedBy(7.dp)
                            ) {

                                Text(
                                    request.email,
                                    color = PaymentText,
                                    fontWeight = FontWeight.Bold
                                )

                                Text(
                                    "Plan: ${request.plan}",
                                    color = PaymentSecondary
                                )

                                Text(
                                    "Amount: ₹${request.amount}",
                                    color = PaymentPrimary
                                )

                                Text(
                                    "UTR: ${request.utr}",
                                    color = PaymentText
                                )

                                Text(
                                    "Customer UID: ${request.uid}",
                                    color = PaymentMuted,
                                    style = MaterialTheme.typography.bodySmall
                                )

                                Text(
                                    "Verify the actual bank credit before approval.",
                                    color = PaymentWarning,
                                    style = MaterialTheme.typography.bodySmall
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement =
                                        Arrangement.spacedBy(8.dp)
                                ) {

                                    Button(
                                        onClick = {

                                            busyId = request.id
                                            message = ""

                                            val batch = db.batch()

                                            val paymentRef = db.collection(
                                                "paymentRequests"
                                            ).document(request.id)

                                            val userRef = db.collection(
                                                "users"
                                            ).document(request.uid)

                                            batch.update(
                                                paymentRef,
                                                "status",
                                                "approved"
                                            )

                                            batch.update(
                                                userRef,
                                                mapOf(
                                                    "subscriptionStatus" to "active",
                                                    "plan" to request.plan
                                                )
                                            )

                                            batch.commit()
                                                .addOnSuccessListener {

                                                    busyId = null
                                                    message =
                                                        "Approved. Membership activated."
                                                }
                                                .addOnFailureListener { error ->

                                                    busyId = null
                                                    message =
                                                        "Approval failed: ${error.localizedMessage}"
                                                }
                                        },
                                        enabled = busyId == null,
                                        modifier = Modifier.weight(1f),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = PaymentPrimary,
                                            contentColor = Color(0xFF08201D)
                                        )
                                    ) {
                                        Text("Approve")
                                    }

                                    OutlinedButton(
                                        onClick = {

                                            busyId = request.id

                                            db.collection("paymentRequests")
                                                .document(request.id)
                                                .update(
                                                    "status",
                                                    "rejected"
                                                )
                                                .addOnSuccessListener {

                                                    busyId = null
                                                    message =
                                                        "Payment request rejected."
                                                }
                                                .addOnFailureListener { error ->

                                                    busyId = null
                                                    message =
                                                        "Reject failed: ${error.localizedMessage}"
                                                }
                                        },
                                        enabled = busyId == null,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Reject")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
