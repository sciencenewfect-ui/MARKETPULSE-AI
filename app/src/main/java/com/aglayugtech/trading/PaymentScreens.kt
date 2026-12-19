
package com.aglayugtech.trading

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import com.google.firebase.Timestamp

private val PaymentBackground = Color(0xFF0B1220)
private val PaymentSurface = Color(0xFF111C2E)
private val PaymentPrimary = Color(0xFF55D6BE)
private val PaymentSecondary = Color(0xFF7AA7FF)
private val PaymentText = Color(0xFFE8EEF8)
private val PaymentMuted = Color(0xFFAAB6CC)
private val PaymentWarning = Color(0xFFFFC16B)
private val PaymentDanger = Color(0xFFFF7185)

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
    MembershipPlan("quarterly", "MONTHLY", 4500, "1 Month"),
    MembershipPlan("yearly", "6 MONTHS", 15000, "6 Months"),
    MembershipPlan("lifetime", "LIFETIME", 35000, "Lifetime")
)

@Composable
fun PaymentScreen(
    uid: String,
    email: String,
    expired: Boolean = false,
    onBack: () -> Unit
) {
    val db = remember { FirebaseFirestore.getInstance() }

    var selectedPlan by remember {
        mutableStateOf(membershipPlans.first())
    }
    var utr by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var success by remember { mutableStateOf(false) }
    var showExpiryDialog by remember(expired) { mutableStateOf(expired) }

    MaterialTheme(colorScheme = PaymentTheme) {
        Scaffold(containerColor = PaymentBackground) { padding ->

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

                    Text(
                        "MARKETPULSE AI",
                        style = MaterialTheme.typography.headlineMedium,
                        color = PaymentPrimary,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        "PREMIUM MEMBERSHIP",
                        color = PaymentSecondary
                    )
                    if (expired) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF49351B))
                        ) {
                            Text(
                                "Your membership has expired. Your account is still logged in. Choose a plan and submit a new payment to renew access.",
                                modifier = Modifier.padding(14.dp),
                                color = PaymentWarning,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    Text(
                        "Choose Your Membership",
                        style = MaterialTheme.typography.titleLarge
                    )

                    Text(
                        email,
                        style = MaterialTheme.typography.bodySmall,
                        color = PaymentMuted
                    )
                }

                items(membershipPlans) { plan ->
                    val selected = selectedPlan.id == plan.id
                    val planAccent = when (plan.id) {
                        "quarterly" -> Color(0xFF55D6BE)
                        "yearly" -> Color(0xFF7AA7FF)
                        else -> Color(0xFFFFC16B)
                    }
                    val planBackground = when (plan.id) {
                        "monthly" -> Color(0xFF10352F)
                        "six_months" -> Color(0xFF172B4B)
                        else -> Color(0xFF3A2B1C)
                    }

                    Card(
                        onClick = {
                            if (!submitting && !success) {
                                selectedPlan = plan
                                message = ""
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 154.dp),
                        shape = RoundedCornerShape(22.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            width = if (selected) 2.dp else 1.dp,
                            color = planAccent.copy(alpha = if (selected) 1f else 0.48f)
                        ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (selected) planBackground else PaymentSurface
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 22.dp, vertical = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    plan.title,
                                    color = planAccent,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    letterSpacing = 1.1.sp
                                )
                                if (selected) {
                                    Surface(
                                        color = planAccent.copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(50)
                                    ) {
                                        Text(
                                            "✓ SELECTED",
                                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                            color = planAccent,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            Text(
                                "₹${plan.amount}",
                                color = PaymentText,
                                style = MaterialTheme.typography.headlineLarge,
                                fontWeight = FontWeight.ExtraBold
                            )
                            Text(
                                plan.duration,
                                color = PaymentMuted,
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                if (plan.id == "lifetime") "ONE-TIME MEMBERSHIP" else "PREMIUM ACCESS",
                                color = planAccent.copy(alpha = 0.9f),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.8.sp
                            )
                        }
                    }
                }

                item {
                    HorizontalDivider(color = Color(0xFF34445E))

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
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Selected Plan: ${selectedPlan.title}")
                            Text(
                                "Amount: ₹${selectedPlan.amount}",
                                color = PaymentPrimary,
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold
                            )

                            Spacer(Modifier.height(14.dp))

                            Image(
                                painter = painterResource(R.drawable.payment_qr),
                                contentDescription = "UPI payment QR",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(290.dp)
                                    .padding(6.dp)
                            )

                            Text(
                                "Scan using PhonePe or another supported UPI app.",
                                color = PaymentMuted
                            )
                            Text(
                                "Verify receiver name and amount before paying.",
                                color = PaymentWarning
                            )
                        }
                    }
                }

                item {
                    Text(
                        "PAYMENT CONFIRMATION",
                        color = PaymentSecondary,
                        fontWeight = FontWeight.Bold
                    )

                    OutlinedTextField(
                        value = utr,
                        onValueChange = {
                            utr = it.filter { c -> c.isLetterOrDigit() }.take(30)
                            message = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("UTR / Transaction ID") },
                        placeholder = { Text("Enter your transaction ID") },
                        singleLine = true,
                        enabled = !submitting && !success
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
                                        "Request submitted. Waiting for Admin verification."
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
                            color = if (success) PaymentPrimary else PaymentWarning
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

        if (expired && showExpiryDialog) {
            AlertDialog(
                onDismissRequest = { showExpiryDialog = false },
                title = {
                    Text(
                        "MEMBERSHIP EXPIRED",
                        color = PaymentDanger,
                        fontWeight = FontWeight.ExtraBold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Aapki membership ki validity poori ho gayi hai. Access dobara chalu karne ke liye nayi membership lein."
                        )
                        Text("Available Membership Plans", fontWeight = FontWeight.Bold)
                        membershipPlans.forEach { plan ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = PaymentSurface),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(plan.title, color = PaymentPrimary, fontWeight = FontWeight.Bold)
                                        Text(plan.duration, color = PaymentMuted)
                                    }
                                    Text("₹${plan.amount}", color = PaymentText, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = { showExpiryDialog = false }) {
                        Text("RENEW MEMBERSHIP")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showExpiryDialog = false }) {
                        Text("Later")
                    }
                },
                containerColor = PaymentBackground,
                titleContentColor = PaymentText,
                textContentColor = PaymentText
            )
        }
    }
}

private data class PaymentRequest(
    val id: String,
    val uid: String,
    val email: String,
    val plan: String,
    val amount: Long,
    val utr: String,
    val status: String,
    val createdAt: Long
)

private data class CustomerRecord(
    val uid: String,
    val email: String,
    val status: String,
    val plan: String,
    val expiresAt: Long?,
    val lifetime: Boolean
)

private fun formatDate(time: Long): String {
    if (time <= 0L) return "Date unavailable"

    return SimpleDateFormat(
        "dd MMM yyyy, hh:mm a",
        Locale.getDefault()
    ).format(time)
}

@Composable
fun AdminPaymentScreen(
    onBack: () -> Unit
) {
    val db = remember { FirebaseFirestore.getInstance() }
    val context = LocalContext.current

    val notificationPrefs = remember {
        context.getSharedPreferences(
            "marketpulse_payment_notifications",
            android.content.Context.MODE_PRIVATE
        )
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                PaymentNotificationScheduler.schedule(context)
            }
        }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            val permissionGranted =
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED

            if (permissionGranted) {
                PaymentNotificationScheduler.schedule(context)
            } else {
                val alreadyAsked = notificationPrefs.getBoolean(
                    "notification_permission_requested",
                    false
                )

                if (!alreadyAsked) {
                    notificationPrefs.edit()
                        .putBoolean(
                            "notification_permission_requested",
                            true
                        )
                        .apply()

                    notificationPermissionLauncher.launch(
                        Manifest.permission.POST_NOTIFICATIONS
                    )
                }
            }
        } else {
            PaymentNotificationScheduler.schedule(context)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            PaymentNotificationScheduler.cancel(context)
        }
    }

    var requests by remember {
        mutableStateOf<List<PaymentRequest>>(emptyList())
    }

    var customers by remember {
        mutableStateOf<List<CustomerRecord>>(emptyList())
    }

    var selectedFilter by remember {
        mutableStateOf("Pending")
    }

    var message by remember {
        mutableStateOf("")
    }

    var newRequestAlert by remember {
        mutableStateOf<String?>(null)
    }

    var busyId by remember {
        mutableStateOf<String?>(null)
    }

    var loading by remember {
        mutableStateOf(true)
    }

    DisposableEffect(db) {
        var firstSnapshot = true
        var previousPendingIds = emptySet<String>()

        val paymentListener: ListenerRegistration =
            db.collection("paymentRequests")
                .addSnapshotListener { snapshot, error ->

                    if (error != null) {
                        message = error.localizedMessage
                            ?: "Unable to load payment requests"
                        loading = false
                        return@addSnapshotListener
                    }

                    val documents = snapshot?.documents ?: emptyList()

                    val updatedRequests = documents.mapNotNull { doc ->
                        val uid = doc.getString("uid")
                            ?: return@mapNotNull null

                        val timestamp = doc.getTimestamp("createdAt")

                        PaymentRequest(
                            id = doc.id,
                            uid = uid,
                            email = doc.getString("email") ?: "",
                            plan = doc.getString("plan") ?: "",
                            amount = doc.getLong("amount") ?: 0L,
                            utr = doc.getString("utr") ?: "",
                            status = doc.getString("status") ?: "unknown",
                            createdAt = timestamp?.toDate()?.time ?: 0L
                        )
                    }

                    val currentPendingIds = updatedRequests
                        .filter { it.status.equals("pending", true) }
                        .map { it.id }
                        .toSet()

                    if (firstSnapshot) {
                        firstSnapshot = false
                    } else {
                        val newIds = currentPendingIds - previousPendingIds

                        if (newIds.isNotEmpty()) {
                            val newest = updatedRequests.firstOrNull {
                                it.id in newIds
                            }

                            newRequestAlert = if (newest != null) {
                                "NEW REQUEST: ${newest.email} • ₹${newest.amount}"
                            } else {
                                "You have a new payment request."
                            }
                        }
                    }

                    previousPendingIds = currentPendingIds
                    requests = updatedRequests.sortedByDescending {
                        it.createdAt
                    }
                    loading = false
                }

        val customerListener: ListenerRegistration =
            db.collection("users")
                .addSnapshotListener { snapshot, error ->

                    if (error != null) {
                        message = error.localizedMessage
                            ?: "Unable to load customer directory"
                        return@addSnapshotListener
                    }

                    customers = snapshot?.documents?.map { doc ->
                        CustomerRecord(
                            uid = doc.id,
                            email = doc.getString("email") ?: "Email not synced yet",
                            status = doc.getString("subscriptionStatus")
                                ?: "inactive",
                            plan = doc.getString("plan") ?: "none",
                            expiresAt = doc.getTimestamp("expiresAt")?.toDate()?.time,
                            lifetime = doc.getBoolean("isLifetime") ?: false
                        )
                    }?.sortedBy { it.email.lowercase() } ?: emptyList()
                }

        onDispose {
            paymentListener.remove()
            customerListener.remove()
        }
    }

    val totalCustomers = customers.size

    val now = System.currentTimeMillis()
    val activeMembers = customers.count {
        it.status.equals("active", true) &&
            (it.lifetime || it.expiresAt == null || it.expiresAt > now)
    }

    val pendingCount = requests.count {
        it.status.equals("pending", true)
    }

    val approvedCount = requests.count {
        it.status.equals("approved", true)
    }

    val rejectedCount = requests.count {
        it.status.equals("rejected", true)
    }

    val visibleRequests = when (selectedFilter) {
        "Pending" -> requests.filter {
            it.status.equals("pending", true)
        }
        "Approved" -> requests.filter {
            it.status.equals("approved", true)
        }
        "Rejected" -> requests.filter {
            it.status.equals("rejected", true)
        }
        else -> requests
    }

    MaterialTheme(colorScheme = PaymentTheme) {
        Scaffold(
            containerColor = PaymentBackground
        ) { padding ->

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp)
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
                    "ADMIN CONTROL CENTER",
                    color = PaymentSecondary
                )

                Spacer(Modifier.height(12.dp))

                if (newRequestAlert != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = Color(0xFF49351B)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                newRequestAlert ?: "",
                                modifier = Modifier.weight(1f),
                                color = PaymentWarning,
                                fontWeight = FontWeight.Bold
                            )
                            TextButton(
                                onClick = { newRequestAlert = null }
                            ) {
                                Text("Dismiss")
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Text(
                    "BUSINESS OVERVIEW",
                    color = PaymentText,
                    fontWeight = FontWeight.Bold
                )

                Spacer(Modifier.height(8.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AdminStatCard(
                        "CUSTOMERS",
                        totalCustomers.toString(),
                        Modifier.weight(1f)
                    )
                    AdminStatCard(
                        "ACTIVE MEMBERS",
                        activeMembers.toString(),
                        Modifier.weight(1f)
                    )
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AdminStatCard(
                        "PENDING",
                        pendingCount.toString(),
                        Modifier.weight(1f),
                        PaymentWarning
                    )
                    AdminStatCard(
                        "APPROVED",
                        approvedCount.toString(),
                        Modifier.weight(1f),
                        PaymentPrimary
                    )
                    AdminStatCard(
                        "REJECTED",
                        rejectedCount.toString(),
                        Modifier.weight(1f),
                        PaymentDanger
                    )
                }

                Spacer(Modifier.height(14.dp))

                Text(
                    "PAYMENT RECORDS",
                    color = PaymentText,
                    fontWeight = FontWeight.Bold
                )

                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf("Pending", "Approved", "Rejected", "All")
                        .forEach { filter ->
                            FilterChip(
                                selected = selectedFilter == filter,
                                onClick = { selectedFilter = filter },
                                label = {
                                    Text(
                                        when (filter) {
                                            "Pending" -> "Pending ($pendingCount)"
                                            "Approved" -> "Approved ($approvedCount)"
                                            "Rejected" -> "Rejected ($rejectedCount)"
                                            else -> "All (${requests.size})"
                                        }
                                    )
                                }
                            )
                        }
                }

                if (message.isNotBlank()) {
                    Text(
                        message,
                        color = PaymentWarning,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (loading) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    color = PaymentPrimary
                                )
                            }
                        }
                    } else if (visibleRequests.isEmpty()) {
                        item {
                            Text(
                                when (selectedFilter) {
                                    "Pending" -> "No pending payment requests."
                                    "Approved" -> "No approved requests yet."
                                    "Rejected" -> "No rejected requests."
                                    else -> "No payment records found."
                                },
                                modifier = Modifier.padding(vertical = 16.dp),
                                color = PaymentMuted
                            )
                        }
                    }

                    items(
                        visibleRequests,
                        key = { it.id }
                    ) { request ->
                        AdminPaymentRequestCard(
                            request = request,
                            busy = busyId == request.id,
                            anyBusy = busyId != null,
                            onApprove = {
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

                                val approvalTime = Calendar.getInstance()
                                val expiryTime = Calendar.getInstance().apply {
                                    timeInMillis = approvalTime.timeInMillis
                                    when (request.plan) {
                                        "quarterly" -> add(Calendar.MONTH, 1)
                                        "yearly" -> add(Calendar.MONTH, 6)
                                    }
                                }
                                val isLifetime = request.plan == "lifetime"
                                val userUpdates = hashMapOf<String, Any>(
                                    "subscriptionStatus" to "active",
                                    "plan" to request.plan,
                                    "membershipStartedAt" to Timestamp(approvalTime.time),
                                    "isLifetime" to isLifetime
                                )
                                if (isLifetime) {
                                    userUpdates["expiresAt"] = FieldValue.delete()
                                } else {
                                    userUpdates["expiresAt"] = Timestamp(expiryTime.time)
                                }
                                batch.update(userRef, userUpdates)

                                batch.commit()
                                    .addOnSuccessListener {
                                        busyId = null
                                        message =
                                            "Membership activated for ${request.email}."
                                    }
                                    .addOnFailureListener { error ->
                                        busyId = null
                                        message =
                                            "Approval failed: ${error.localizedMessage}"
                                    }
                            },
                            onReject = {
                                busyId = request.id
                                message = ""

                                db.collection("paymentRequests")
                                    .document(request.id)
                                    .update("status", "rejected")
                                    .addOnSuccessListener {
                                        busyId = null
                                        message = "Payment request rejected."
                                    }
                                    .addOnFailureListener { error ->
                                        busyId = null
                                        message =
                                            "Reject failed: ${error.localizedMessage}"
                                    }
                            }
                        )
                    }

                    item {
                        HorizontalDivider(
                            color = Color(0xFF34445E)
                        )

                        Spacer(Modifier.height(8.dp))

                        Text(
                            "CUSTOMER DIRECTORY",
                            color = PaymentPrimary,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            "All registered customer accounts: ${customers.size}",
                            color = PaymentMuted
                        )
                    }

                    if (customers.isEmpty()) {
                        item {
                            Text(
                                "No customer profiles found.",
                                color = PaymentMuted
                            )
                        }
                    }

                    items(
                        customers,
                        key = { "customer_${it.uid}" }
                    ) { customer ->
                        CustomerDirectoryCard(customer)
                    }
                }
            }
        }
    }
}

@Composable
private fun AdminStatCard(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = PaymentPrimary
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = PaymentSurface
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                title,
                color = PaymentMuted,
                style = MaterialTheme.typography.labelSmall
            )
            Text(
                value,
                color = valueColor,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun CustomerDirectoryCard(
    customer: CustomerRecord
) {
    val active = customer.status.equals("active", true)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(
            containerColor = PaymentSurface
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                customer.email,
                color = PaymentText,
                fontWeight = FontWeight.Bold
            )

            Text(
                "Membership: ${customer.status.uppercase()}",
                color = if (active) PaymentPrimary else PaymentWarning,
                fontWeight = FontWeight.Bold
            )

            Text(
                "Plan: ${customer.plan.uppercase()}",
                color = PaymentSecondary
            )
            Text(
                if (customer.lifetime) "Expiry: LIFETIME" else
                    "Expiry: ${customer.expiresAt?.let(::formatDate) ?: "Not set"}",
                color = if (customer.lifetime || (customer.expiresAt ?: 0L) > System.currentTimeMillis()) PaymentPrimary else PaymentDanger,
                fontWeight = FontWeight.SemiBold
            )

            Text(
                "Customer UID:",
                color = PaymentMuted,
                style = MaterialTheme.typography.labelSmall
            )

            Text(
                customer.uid,
                color = PaymentMuted,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun AdminPaymentRequestCard(
    request: PaymentRequest,
    busy: Boolean,
    anyBusy: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    val statusColor = when (request.status.lowercase()) {
        "approved" -> PaymentPrimary
        "rejected" -> PaymentDanger
        else -> PaymentWarning
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = PaymentSurface
        )
    ) {
        Column(
            modifier = Modifier.padding(15.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Text(
                request.email,
                color = PaymentText,
                fontWeight = FontWeight.Bold
            )

            Text(
                "Status: ${request.status.uppercase()}",
                color = statusColor,
                fontWeight = FontWeight.Bold
            )

            Text("Plan: ${request.plan}", color = PaymentSecondary)
            Text(
                "Amount: ₹${request.amount}",
                color = PaymentPrimary,
                fontWeight = FontWeight.Bold
            )
            Text("UTR: ${request.utr}", color = PaymentText)
            Text(
                "Submitted: ${formatDate(request.createdAt)}",
                color = PaymentMuted,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Customer UID: ${request.uid}",
                color = PaymentMuted,
                style = MaterialTheme.typography.bodySmall
            )

            if (request.status.equals("pending", true)) {
                Text(
                    "Verify the actual bank credit before approval.",
                    color = PaymentWarning,
                    style = MaterialTheme.typography.bodySmall
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onApprove,
                        enabled = !anyBusy,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PaymentPrimary,
                            contentColor = Color(0xFF08201D)
                        )
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = Color(0xFF08201D)
                            )
                        } else {
                            Text("Approve")
                        }
                    }

                    OutlinedButton(
                        onClick = onReject,
                        enabled = !anyBusy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reject")
                    }
                }
            }
        }
    }
}
