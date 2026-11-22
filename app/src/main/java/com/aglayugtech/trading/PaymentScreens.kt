
package com.aglayugtech.trading

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore

private data class MembershipPlan(
    val id: String,
    val title: String,
    val amount: Int,
    val duration: String
)

private val membershipPlans = listOf(
    MembershipPlan("monthly", "Monthly", 1499, "1 Month"),
    MembershipPlan("quarterly", "Quarterly", 3999, "3 Months"),
    MembershipPlan("yearly", "Yearly", 11999, "1 Year"),
    MembershipPlan("lifetime", "Lifetime", 24999, "Lifetime")
)

@Composable
fun PaymentScreen(
    uid: String,
    email: String,
    onBack: () -> Unit
) {
    val db = remember { FirebaseFirestore.getInstance() }

    var selectedPlan by remember {
        mutableStateOf(membershipPlans.first())
    }

    var utr by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            TextButton(onClick = onBack) {
                Text("← Back")
            }

            Text(
                "MARKETPULSE AI",
                style = MaterialTheme.typography.headlineMedium
            )

            Text(
                "Choose Your Membership",
                style = MaterialTheme.typography.titleLarge
            )
        }

        items(membershipPlans) { plan ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (selectedPlan.id == plan.id)
                        MaterialTheme.colorScheme.primaryContainer
                    else
                        MaterialTheme.colorScheme.surfaceVariant
                ),
                onClick = {
                    selectedPlan = plan
                    message = ""
                }
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        plan.title,
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text("₹${plan.amount}")
                    Text(plan.duration)
                    if (selectedPlan.id == plan.id) {
                        Text("Selected ✓")
                    }
                }
            }
        }

        item {
            HorizontalDivider()

            Text(
                "Scan QR and Pay",
                style = MaterialTheme.typography.titleLarge
            )

            Text("Amount: ₹${selectedPlan.amount}")

            Image(
                painter = painterResource(R.drawable.payment_qr),
                contentDescription = "Payment QR Code",
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .padding(12.dp)
            )

            Text(
                "Pay using PhonePe or another supported UPI app. " +
                    "Verify the receiver name and amount before paying."
            )
        }

        item {
            OutlinedTextField(
                value = utr,
                onValueChange = {
                    utr = it.filter { c -> c.isLetterOrDigit() }
                        .take(30)
                    message = ""
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("UTR / Transaction ID") },
                singleLine = true
            )

            Button(
                onClick = {
                    if (utr.length < 8) {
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
                            utr = ""
                            message = "Request submitted. Waiting for Admin verification."
                        }
                        .addOnFailureListener { error ->
                            submitting = false
                            message = "Submission failed: ${error.message}"
                        }
                },
                enabled = !submitting,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (submitting) "Submitting..."
                    else "Submit Payment Details"
                )
            }

            Text(
                "Membership activates only after Admin verifies the payment.",
                style = MaterialTheme.typography.bodySmall
            )

            if (message.isNotBlank()) {
                Text(message)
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
    val db = remember { FirebaseFirestore.getInstance() }

    var requests by remember {
        mutableStateOf<List<PaymentRequest>>(emptyList())
    }
    var message by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        val listener = db.collection("paymentRequests")
            .whereEqualTo("status", "pending")
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    message = error.message ?: "Unable to load requests"
                    return@addSnapshotListener
                }

                requests = snapshot?.documents?.mapNotNull { doc ->
                    val uid = doc.getString("uid") ?: return@mapNotNull null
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

        onDispose { listener.remove() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        TextButton(onClick = onBack) {
            Text("← Back")
        }

        Text(
            "ADMIN PAYMENT REQUESTS",
            style = MaterialTheme.typography.headlineSmall
        )

        if (message.isNotBlank()) {
            Text(message)
        }

        if (requests.isEmpty()) {
            Text("No pending payment requests.")
        }

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(requests, key = { it.id }) { request ->
                Card(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(request.email)
                        Text("Plan: ${request.plan}")
                        Text("Amount: ₹${request.amount}")
                        Text("UTR: ${request.utr}")
                        Text("Customer UID: ${request.uid}")

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val batch = db.batch()

                                    val paymentRef = db.collection(
                                        "paymentRequests"
                                    ).document(request.id)

                                    val userRef = db.collection("users")
                                        .document(request.uid)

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
                                            message = "Payment approved and membership activated."
                                        }
                                        .addOnFailureListener { error ->
                                            message = "Approval failed: ${error.message}"
                                        }
                                }
                            ) {
                                Text("Approve")
                            }

                            OutlinedButton(
                                onClick = {
                                    db.collection("paymentRequests")
                                        .document(request.id)
                                        .update("status", "rejected")
                                        .addOnSuccessListener {
                                            message = "Payment request rejected."
                                        }
                                        .addOnFailureListener { error ->
                                            message = "Reject failed: ${error.message}"
                                        }
                                }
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
