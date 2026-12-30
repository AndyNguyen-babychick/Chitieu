package com.andy.moneytracker

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.andy.moneytracker.data.AppDatabase
import com.andy.moneytracker.data.Transaction
import com.andy.moneytracker.util.ClosingPeriod
import com.andy.moneytracker.util.ExcelExporter
import com.andy.moneytracker.util.ParserUtil
import com.andy.moneytracker.util.ThousandSeparatorTransformation
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

data class PendingCameraTx(
    val bitmap: Bitmap,
    val hash: String,
    val rawText: String,
    val type: String,
    val amount: Long,
    val accountLast4: String,
    val timestamp: Long? = null,
    val counterpartyName: String = "Không rõ",
    val counterpartyAccount: String = "Không rõ"
)

private fun deleteImageIfExists(path: String?) {
    if (path.isNullOrBlank()) return
    try {
        val f = File(path)
        if (f.exists()) f.delete()
    } catch (_: Exception) {}
}

class MainActivity : ComponentActivity() {
    private lateinit var db: AppDatabase
    private val pendingCameraTx = mutableStateOf<PendingCameraTx?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = AppDatabase.getDatabase(this)
        handleSharedImage(intent)

        setContent {
            MaterialTheme {
                MainScreen(
                    db = db,
                    pendingTx = pendingCameraTx.value,
                    onConfirmPending = { tx ->
                        saveConfirmedCameraTx(tx)
                        pendingCameraTx.value = null
                    },
                    onDismissPending = { pendingCameraTx.value = null },
                    onProcessImageUri = { uri -> processImageUri(uri, "IMAGE_SHARE") },
                    onProcessCameraUri = { uri -> processCameraUri(uri) }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSharedImage(intent)
    }

    private fun handleSharedImage(intent: Intent?) {
        if (NasSmbSyncManager.getRole(this) == NasSmbSyncManager.ROLE_IN) return
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            if (uri != null) processImageUri(uri, "IMAGE_SHARE")
        }
    }

    private fun processImageUri(uri: Uri, source: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputStream = contentResolver.openInputStream(uri) ?: return@launch
                val hash = ParserUtil.computeSha256(inputStream)
                inputStream.close()

                if (db.transactionDao().isImageHashExists(hash)) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "⚠️ Ảnh bị trùng! Đã bỏ qua.", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val image = InputImage.fromFilePath(this@MainActivity, uri)
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val result = recognizer.process(image).await()
                val parsed = ParserUtil.parseText(result.text)

                if (parsed != null) {
                    val savedPath = ParserUtil.saveImageFromUri(this@MainActivity, uri, hash)
                    val txTime = parsed.timestamp ?: System.currentTimeMillis()
                    val partnerInfo = ParserUtil.extractCounterparty(result.text, parsed.type, txTime, parsed.accountLast4)
                    val partnerNote = ParserUtil.formatCounterpartyNote(partnerInfo, parsed.type)
                    val timeLabel = if (parsed.timestamp != null) {
                        " [GD: ${SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(parsed.timestamp))}]"
                    } else ""
                    db.transactionDao().insert(
                        Transaction(
                            type = parsed.type,
                            amount = parsed.amount,
                            accountLast4 = parsed.accountLast4,
                            bankPackage = "OCR_IMAGE",
                            rawContent = "$partnerNote\n${result.text}$timeLabel",
                            source = source,
                            imageHash = hash,
                            imagePath = savedPath,
                            timestamp = txTime
                        )
                    )
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "✅ Đã ghi nhận: ${ParserUtil.formatVnd(parsed.amount)}", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Không tìm thấy số tiền trong ảnh.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Lỗi đọc ảnh: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun processCameraUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputStream = contentResolver.openInputStream(uri) ?: return@launch
                val hash = ParserUtil.computeSha256(inputStream)
                inputStream.close()

                if (db.transactionDao().isImageHashExists(hash)) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "⚠️ Ảnh chụp bị trùng!", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val image = InputImage.fromFilePath(this@MainActivity, uri)
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val result = recognizer.process(image).await()
                val parsed = ParserUtil.parseText(result.text)

                val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                if (bitmap != null) {
                    val resolvedType = parsed?.type ?: "OUT"
                    val resolvedLast4 = parsed?.accountLast4 ?: "Khác"
                    val resolvedTime = parsed?.timestamp ?: System.currentTimeMillis()
                    val partnerInfo = ParserUtil.extractCounterparty(result.text, resolvedType, resolvedTime, resolvedLast4)
                    withContext(Dispatchers.Main) {
                        pendingCameraTx.value = PendingCameraTx(
                            bitmap = bitmap,
                            hash = hash,
                            rawText = result.text,
                            type = resolvedType,
                            amount = parsed?.amount ?: 0L,
                            accountLast4 = resolvedLast4,
                            timestamp = parsed?.timestamp,
                            counterpartyName = partnerInfo.name,
                            counterpartyAccount = partnerInfo.account
                        )
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Lỗi xử lý camera: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveConfirmedCameraTx(pending: PendingCameraTx) {
        lifecycleScope.launch(Dispatchers.IO) {
            val savedPath = ParserUtil.saveBitmapToFile(this@MainActivity, pending.bitmap, pending.hash)
            val txTime = pending.timestamp ?: System.currentTimeMillis()
            val dateStr = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(txTime))
            val partnerInfo = com.andy.moneytracker.util.CounterpartyInfo(
                name = pending.counterpartyName.ifBlank { "Không rõ" },
                account = pending.counterpartyAccount.ifBlank {
                    if (pending.accountLast4 != "Khác") "*${pending.accountLast4}" else "Không rõ"
                },
                dateStr = dateStr
            )
            val partnerNote = ParserUtil.formatCounterpartyNote(partnerInfo, pending.type)
            val timeNote = if (pending.timestamp != null) {
                " [GD trên bill: ${SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(pending.timestamp))}]"
            } else ""
            db.transactionDao().insert(
                Transaction(
                    type = pending.type,
                    amount = pending.amount,
                    accountLast4 = pending.accountLast4,
                    bankPackage = "CAMERA_OCR",
                    rawContent = "$partnerNote\n${pending.rawText}$timeNote",
                    source = "CAMERA",
                    imageHash = pending.hash,
                    imagePath = savedPath,
                    timestamp = txTime
                )
            )
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "✅ Đã xác nhận & lưu: ${ParserUtil.formatVnd(pending.amount)}", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
fun highContrastChipColors(selectedColor: Color): SelectableChipColors {
    return FilterChipDefaults.filterChipColors(
        selectedContainerColor = selectedColor,
        selectedLabelColor = Color.White,
        containerColor = Color.White,
        labelColor = Color(0xFF212121)
    )
}

@Composable
fun highContrastChipBorder(selected: Boolean, selectedColor: Color): BorderStroke {
    return BorderStroke(
        width = if (selected) 0.dp else 1.dp,
        color = if (selected) selectedColor else Color(0xFF9E9E9E)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    db: AppDatabase,
    pendingTx: PendingCameraTx?,
    onConfirmPending: (PendingCameraTx) -> Unit,
    onDismissPending: () -> Unit,
    onProcessImageUri: (Uri) -> Unit,
    onProcessCameraUri: (Uri) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var nasRole by remember { mutableStateOf(NasSmbSyncManager.getRole(context)) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var showBankDialog by remember { mutableStateOf(false) }
    var showPinSettingsDialog by remember { mutableStateOf(false) }
    var showHiddenConfigDialog by remember { mutableStateOf(false) }
    var showHeaderPinDialog by remember { mutableStateOf(false) }
    var viewerUnlocked by remember { mutableStateOf(!ParserUtil.hasPin(context)) }
    var showViewerPinDialog by remember { mutableStateOf(false) }
    var isUploadingNas by remember { mutableStateOf(false) }
    var closingPeriods by remember { mutableStateOf(ParserUtil.getClosingPeriods(context)) }
    val closedTxIds = remember(closingPeriods) { closingPeriods.flatMap { it.txIds }.toSet() }

    val allList by db.transactionDao().getAll().collectAsState(initial = emptyList())
    val activeList = remember(allList, closedTxIds) { allList.filter { !closedTxIds.contains(it.id) } }
    val inList = remember(activeList) { activeList.filter { it.type == "IN" } }
    val outList = remember(activeList) { activeList.filter { it.type == "OUT" } }

    fun triggerUploadToNas() {
        if (isUploadingNas) return
        isUploadingNas = true
        scope.launch {
            val initBal = ParserUtil.getInitialBalance(context)
            val periodsNow = ParserUtil.getClosingPeriods(context)
            val res = NasSmbSyncManager.uploadSnapshot(context, initBal, periodsNow, allList)
            isUploadingNas = false
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            val msg = if (res.success) "Đã đẩy lên NAS lúc $timeStr" else res.message
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    val pickImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onProcessImageUri(it) }
    }

    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) tempCameraUri?.let { onProcessCameraUri(it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // Nút ẩn: chạm tiêu đề để mở cấu hình PIN 4 số, vai trò ("out"/"in") & NAS SMB
                    Text(
                        text = "Quản lý Chi Tiêu",
                        modifier = Modifier.clickable {
                            if (ParserUtil.hasPin(context)) {
                                showHeaderPinDialog = true
                            } else {
                                showHiddenConfigDialog = true
                            }
                        }
                    )
                },
                actions = {
                    if (nasRole == NasSmbSyncManager.ROLE_OUT) {
                        IconButton(
                            enabled = !isUploadingNas,
                            onClick = { triggerUploadToNas() }
                        ) {
                            Icon(Icons.Default.CloudUpload, contentDescription = "Đồng bộ lên NAS")
                        }
                        IconButton(onClick = { scope.launch { ExcelExporter.exportTransactions(context, allList) } }) {
                            Icon(Icons.Default.FileDownload, contentDescription = "Xuất Excel (.xlsx)")
                        }
                        IconButton(onClick = { pickImageLauncher.launch("image/*") }) {
                            Icon(Icons.Default.Image, contentDescription = "Chọn ảnh bill")
                        }
                        IconButton(onClick = {
                            val dir = File(context.cacheDir, "camera_temp").apply { mkdirs() }
                            val photoFile = File(dir, "cam_${System.currentTimeMillis()}.jpg")
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
                            tempCameraUri = uri
                            cameraLauncher.launch(uri)
                        }) {
                            Icon(Icons.Default.CameraAlt, contentDescription = "Chụp camera")
                        }
                        IconButton(onClick = { showBankDialog = true }) {
                            Icon(Icons.Default.AccountBalance, contentDescription = "Chọn app bank")
                        }
                        IconButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        }) {
                            Icon(Icons.Default.NotificationsActive, contentDescription = "Cấp quyền")
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (nasRole == NasSmbSyncManager.ROLE_OUT) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.CallReceived, null) },
                        label = { Text("Nhận") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.CallMade, null) },
                        label = { Text("Chuyển") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.Assessment, null) },
                        label = { Text("Tổng kết") }
                    )
                }
            } else {
                NavigationBar {
                    NavigationBarItem(
                        selected = true,
                        onClick = {},
                        icon = { Icon(Icons.Default.Visibility, null) },
                        label = { Text("Theo dõi") }
                    )
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (nasRole == NasSmbSyncManager.ROLE_IN) {
                if (!viewerUnlocked && ParserUtil.hasPin(context)) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                            Text("Tab Theo dõi được bảo vệ bằng mã PIN 4 số")
                            Button(onClick = { showViewerPinDialog = true }) {
                                Text("Mở khóa Theo dõi")
                            }
                        }
                    }
                } else {
                    ViewerFollowTab()
                }
            } else {
                when (selectedTab) {
                    0 -> GroupedTransactionTab(
                        transactions = inList,
                        color = Color(0xFF2E7D32),
                        onUpdate = { tx -> scope.launch(Dispatchers.IO) { db.transactionDao().update(tx) } },
                        onDelete = { tx ->
                            scope.launch(Dispatchers.IO) {
                                deleteImageIfExists(tx.imagePath)
                                db.transactionDao().delete(tx)
                            }
                        }
                    )
                    1 -> GroupedTransactionTab(
                        transactions = outList,
                        color = Color(0xFFC62828),
                        onUpdate = { tx -> scope.launch(Dispatchers.IO) { db.transactionDao().update(tx) } },
                        onDelete = { tx ->
                            scope.launch(Dispatchers.IO) {
                                deleteImageIfExists(tx.imagePath)
                                db.transactionDao().delete(tx)
                            }
                        }
                    )
                    2 -> SummaryTab(
                        db = db,
                        activeList = activeList,
                        allList = allList,
                        periods = closingPeriods,
                        isUploadingNas = isUploadingNas,
                        onUploadNas = { triggerUploadToNas() },
                        onPeriodsChanged = { closingPeriods = it }
                    )
                }
            }
        }
    }

    if (showHeaderPinDialog) {
        VerifyPinDialog(
            title = "Xác thực mở cấu hình ẩn",
            onSuccess = {
                showHeaderPinDialog = false
                showHiddenConfigDialog = true
            },
            onDismiss = { showHeaderPinDialog = false }
        )
    }

    if (showViewerPinDialog) {
        VerifyPinDialog(
            title = "Mở khóa tab Theo dõi",
            onSuccess = {
                showViewerPinDialog = false
                viewerUnlocked = true
            },
            onDismiss = { showViewerPinDialog = false }
        )
    }

    if (showHiddenConfigDialog) {
        HiddenConfigDialog(
            onOpenPinSettings = {
                showHiddenConfigDialog = false
                showPinSettingsDialog = true
            },
            onSaved = { newRole ->
                nasRole = newRole
                if (newRole == NasSmbSyncManager.ROLE_IN) {
                    viewerUnlocked = !ParserUtil.hasPin(context)
                }
                showHiddenConfigDialog = false
            },
            onDismiss = { showHiddenConfigDialog = false }
        )
    }

    if (showBankDialog) {
        BankSelectorDialog(onDismiss = { showBankDialog = false })
    }

    if (showPinSettingsDialog) {
        PinSettingsDialog(onDismiss = { showPinSettingsDialog = false })
    }

    if (pendingTx != null) {
        var amountStr by remember(pendingTx) { mutableStateOf(if (pendingTx.amount > 0) pendingTx.amount.toString() else "") }
        var last4Str by remember(pendingTx) { mutableStateOf(pendingTx.accountLast4) }
        var type by remember(pendingTx) { mutableStateOf(pendingTx.type) }
        var partnerNameStr by remember(pendingTx) { mutableStateOf(pendingTx.counterpartyName) }
        var partnerAccStr by remember(pendingTx) { mutableStateOf(pendingTx.counterpartyAccount) }
        val dateLabel = if (pendingTx.timestamp != null) {
            SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(pendingTx.timestamp))
        } else "Không đọc được (dùng giờ hiện tại)"

        AlertDialog(
            onDismissRequest = onDismissPending,
            title = { Text("Kiểm tra ảnh chụp") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Image(
                        bitmap = pendingTx.bitmap.asImageBitmap(),
                        contentDescription = "Ảnh vừa chụp",
                        modifier = Modifier.fillMaxWidth().height(140.dp)
                    )
                    Text("Thời gian trên bill: $dateLabel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = type == "IN",
                            onClick = { type = "IN" },
                            label = { Text("Nhận tiền (+)", maxLines = 1, fontWeight = if (type == "IN") FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFF2E7D32)),
                            border = highContrastChipBorder(type == "IN", Color(0xFF2E7D32)),
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = type == "OUT",
                            onClick = { type = "OUT" },
                            label = { Text("Chuyển tiền (-)", maxLines = 1, fontWeight = if (type == "OUT") FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFFC62828)),
                            border = highContrastChipBorder(type == "OUT", Color(0xFFC62828)),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = amountStr,
                        onValueChange = { amountStr = it.filter { c -> c.isDigit() } },
                        label = { Text("Số tiền (VNĐ)") },
                        visualTransformation = ThousandSeparatorTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = partnerNameStr,
                        onValueChange = { partnerNameStr = it },
                        label = { Text(if (type == "IN") "Tên người chuyển" else "Tên người nhận") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = partnerAccStr,
                        onValueChange = { partnerAccStr = it },
                        label = { Text(if (type == "IN") "STK người chuyển" else "STK người nhận") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = last4Str,
                        onValueChange = { last4Str = it },
                        label = { Text("4 số đuôi TK") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val amt = amountStr.toLongOrNull() ?: 0L
                    if (amt > 0) {
                        onConfirmPending(
                            pendingTx.copy(
                                type = type,
                                amount = amt,
                                accountLast4 = last4Str.ifBlank { "Khác" },
                                counterpartyName = partnerNameStr.ifBlank { "Không rõ" },
                                counterpartyAccount = partnerAccStr.ifBlank { "Không rõ" }
                            )
                        )
                    }
                }) { Text("Xác nhận lưu") }
            },
            dismissButton = {
                TextButton(onClick = onDismissPending) { Text("Hủy / Chụp lại") }
            }
        )
    }
}

@Composable
fun HiddenConfigDialog(
    onOpenPinSettings: () -> Unit,
    onSaved: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { NasSmbSyncManager.getConfig(context) }

    var role by remember { mutableStateOf(initial.role) }
    var host by remember { mutableStateOf(initial.host) }
    var share by remember { mutableStateOf(initial.share) }
    var path by remember { mutableStateOf(initial.path) }
    var user by remember { mutableStateOf(initial.user) }
    var pass by remember { mutableStateOf(initial.pass) }
    var filename by remember { mutableStateOf(initial.filename) }

    var isBusy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var showDeletePinVerify by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    fun currentConfig() = NasConfig(
        role = role,
        host = host,
        share = share,
        path = path,
        user = user,
        pass = pass,
        filename = filename.ifBlank { NasSmbSyncManager.DEFAULT_FILENAME }
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cấu hình ẩn (PIN & NAS SMB)") },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    OutlinedButton(
                        onClick = onOpenPinSettings,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (ParserUtil.hasPin(context)) "Đổi / Tắt mã PIN 4 số" else "Đặt mã PIN 4 số")
                    }
                }
                item {
                    Text("Mã vai trò thiết bị", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = role == NasSmbSyncManager.ROLE_OUT,
                            onClick = { role = NasSmbSyncManager.ROLE_OUT },
                            label = { Text("out (Gửi)", maxLines = 1, fontWeight = if (role == NasSmbSyncManager.ROLE_OUT) FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFF1565C0)),
                            border = highContrastChipBorder(role == NasSmbSyncManager.ROLE_OUT, Color(0xFF1565C0)),
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = role == NasSmbSyncManager.ROLE_IN,
                            onClick = { role = NasSmbSyncManager.ROLE_IN },
                            label = { Text("in (Xem)", maxLines = 1, fontWeight = if (role == NasSmbSyncManager.ROLE_IN) FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFF4527A0)),
                            border = highContrastChipBorder(role == NasSmbSyncManager.ROLE_IN, Color(0xFF4527A0)),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                item {
                    Text("Cấu hình WD My Cloud PR4100 (SMB)", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                }
                item {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("Host / IP NAS (LAN hoặc VPN)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    OutlinedTextField(
                        value = share,
                        onValueChange = { share = it },
                        label = { Text("Tên Share (VD: Public)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    OutlinedTextField(
                        value = path,
                        onValueChange = { path = it },
                        label = { Text("Thư mục con (VD: chitieu)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    OutlinedTextField(
                        value = user,
                        onValueChange = { user = it },
                        label = { Text("Username SMB") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("Password SMB") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    OutlinedTextField(
                        value = filename,
                        onValueChange = { filename = it },
                        label = { Text("Tên file snapshot") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                item {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !isBusy,
                            onClick = {
                                isBusy = true
                                statusText = "Đang kiểm tra kết nối..."
                                statusIsError = false
                                val cfg = currentConfig()
                                scope.launch {
                                    val res = NasSmbSyncManager.testConnection(cfg)
                                    isBusy = false
                                    statusText = res.message
                                    statusIsError = !res.success
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Kiểm tra", maxLines = 1)
                        }
                        if (role == NasSmbSyncManager.ROLE_OUT) {
                            OutlinedButton(
                                enabled = !isBusy,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFC62828)),
                                border = BorderStroke(1.dp, Color(0xFFC62828)),
                                onClick = {
                                    if (ParserUtil.hasPin(context)) {
                                        showDeletePinVerify = true
                                    } else {
                                        showDeleteConfirm = true
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Xóa trên NAS", maxLines = 1)
                            }
                        }
                    }
                }
                if (statusText != null) {
                    item {
                        Text(
                            statusText!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (statusIsError) Color(0xFFC62828) else Color(0xFF2E7D32)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !isBusy,
                onClick = {
                    val cfg = currentConfig()
                    NasSmbSyncManager.saveConfig(context, cfg)
                    Toast.makeText(context, "Đã lưu cấu hình (vai trò: ${cfg.role})", Toast.LENGTH_SHORT).show()
                    onSaved(cfg.role)
                }
            ) { Text("Lưu") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Đóng") }
        }
    )

    if (showDeletePinVerify) {
        VerifyPinDialog(
            title = "Xác thực PIN để xóa file NAS",
            onSuccess = {
                showDeletePinVerify = false
                showDeleteConfirm = true
            },
            onDismiss = { showDeletePinVerify = false }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Xác nhận xóa file trên NAS") },
            text = { Text("Bạn có chắc muốn xóa ${filename.ifBlank { NasSmbSyncManager.DEFAULT_FILENAME }} (và file .tmp nếu có) trên NAS?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    onClick = {
                        showDeleteConfirm = false
                        val cfg = currentConfig()
                        NasSmbSyncManager.saveConfig(context, cfg)
                        isBusy = true
                        statusText = "Đang xóa file trên NAS..."
                        statusIsError = false
                        scope.launch {
                            val res = NasSmbSyncManager.deleteSnapshot(context)
                            isBusy = false
                            statusText = res.message
                            statusIsError = !res.success
                            Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                        }
                    }
                ) { Text("Xóa vĩnh viễn") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Hủy") }
            }
        )
    }
}

@Composable
fun ViewerFollowTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf(NasSmbSyncManager.getCachedSnapshot(context)) }
    var isSyncing by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }

    val dateTimeFmt = remember { SimpleDateFormat("HH:mm dd/MM/yyyy", Locale.getDefault()) }
    val dayFmt = remember { SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()) }
    val monthFmt = remember { SimpleDateFormat("MM/yyyy", Locale.getDefault()) }
    val todayStr = dayFmt.format(Date())
    val thisMonthStr = monthFmt.format(Date())

    val txAll = snapshot?.transactions ?: emptyList()
    val initBal = snapshot?.initialBalance ?: 0L

    val inDay = txAll.filter { it.type == "IN" && dayFmt.format(Date(it.timestamp)) == todayStr }.sumOf { it.amount }
    val inMonth = txAll.filter { it.type == "IN" && monthFmt.format(Date(it.timestamp)) == thisMonthStr }.sumOf { it.amount }
    val totalIn = txAll.filter { it.type == "IN" }.sumOf { it.amount }

    val outDay = txAll.filter { it.type == "OUT" && dayFmt.format(Date(it.timestamp)) == todayStr }.sumOf { it.amount }
    val outMonth = txAll.filter { it.type == "OUT" && monthFmt.format(Date(it.timestamp)) == thisMonthStr }.sumOf { it.amount }
    val totalOut = txAll.filter { it.type == "OUT" }.sumOf { it.amount }
    val remaining = (totalIn + initBal) - totalOut

    val filteredTx = remember(txAll, searchQuery) {
        val q = searchQuery.trim()
        val sorted = txAll.sortedByDescending { it.timestamp }
        if (q.isEmpty()) sorted else sorted.filter { tx ->
            tx.content.contains(q, ignoreCase = true) ||
                tx.counterpartyName.contains(q, ignoreCase = true) ||
                tx.counterpartyAccount.contains(q, ignoreCase = true) ||
                tx.amount.toString().contains(q.replace(",", "").replace(".", ""))
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val updatedLabel = if (snapshot != null && snapshot!!.updatedAt > 0L) {
                        "Cập nhật từ Pixel lúc: ${dateTimeFmt.format(Date(snapshot!!.updatedAt))}"
                    } else {
                        "Chưa có dữ liệu đồng bộ từ NAS."
                    }
                    Text(updatedLabel, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    Button(
                        enabled = !isSyncing,
                        onClick = {
                            isSyncing = true
                            statusMsg = null
                            scope.launch {
                                val res = NasSmbSyncManager.downloadSnapshot(context)
                                isSyncing = false
                                if (res.success && res.snapshot != null) {
                                    snapshot = res.snapshot
                                }
                                statusMsg = res.message
                                Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isSyncing) "Đang tải..." else "Đồng bộ từ NAS")
                    }
                    if (statusMsg != null) {
                        Text(statusMsg!!, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("SỐ TIỀN CÒN LẠI", fontWeight = FontWeight.Bold)
                    Text(
                        ParserUtil.formatVnd(remaining),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (remaining >= 0) Color(0xFF1B5E20) else Color(0xFFC62828)
                    )
                    Text("Tiền điều chỉnh tay: ${ParserUtil.formatVnd(initBal)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("TIỀN NHẬN (+)", fontWeight = FontWeight.Bold, color = Color(0xFF2E7D32))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong ngày ($todayStr):")
                        Text("+${ParserUtil.formatVnd(inDay)}", color = Color(0xFF2E7D32))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong tháng ($thisMonthStr):")
                        Text("+${ParserUtil.formatVnd(inMonth)}", color = Color(0xFF2E7D32))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Tổng đã nhận:", fontWeight = FontWeight.SemiBold)
                        Text("+${ParserUtil.formatVnd(totalIn)}", fontWeight = FontWeight.SemiBold, color = Color(0xFF2E7D32))
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("TIỀN CHUYỂN RA (-)", fontWeight = FontWeight.Bold, color = Color(0xFFC62828))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong ngày ($todayStr):")
                        Text("-${ParserUtil.formatVnd(outDay)}", color = Color(0xFFC62828))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong tháng ($thisMonthStr):")
                        Text("-${ParserUtil.formatVnd(outMonth)}", color = Color(0xFFC62828))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Tổng đã chuyển ra:", fontWeight = FontWeight.SemiBold)
                        Text("-${ParserUtil.formatVnd(totalOut)}", fontWeight = FontWeight.SemiBold, color = Color(0xFFC62828))
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Tìm đối tác, STK, nội dung, số tiền...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Xóa tìm kiếm")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (filteredTx.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                    Text("Chưa có giao dịch hiển thị.", color = Color.Gray)
                }
            }
        } else {
            items(filteredTx) { tx ->
                val isIn = tx.type == "IN"
                val color = if (isIn) Color(0xFF2E7D32) else Color(0xFFC62828)
                val dateOnly = dayFmt.format(Date(tx.timestamp))
                val partnerLine = if (isIn) {
                    "Từ: ${tx.counterpartyName} | STK: ${tx.counterpartyAccount} | $dateOnly"
                } else {
                    "Đến: ${tx.counterpartyName} | STK: ${tx.counterpartyAccount}"
                }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                (if (isIn) "+" else "-") + ParserUtil.formatVnd(tx.amount),
                                color = color,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(tx.timestamp)),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(partnerLine, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = color)
                        if (tx.content.isNotBlank()) {
                            Text(tx.content, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PinSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val hasExistingPin = remember { ParserUtil.hasPin(context) }
    var oldPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (hasExistingPin) "Đổi / Tắt mã PIN 4 số" else "Đặt mã PIN 4 số") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasExistingPin) {
                    OutlinedTextField(
                        value = oldPin,
                        onValueChange = { if (it.length <= 4) oldPin = it.filter { c -> c.isDigit() } },
                        label = { Text("Mã PIN hiện tại (4 số)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = newPin,
                    onValueChange = { if (it.length <= 4) newPin = it.filter { c -> c.isDigit() } },
                    label = { Text("Mã PIN mới (4 số)") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = confirmPin,
                    onValueChange = { if (it.length <= 4) confirmPin = it.filter { c -> c.isDigit() } },
                    label = { Text("Nhập lại mã PIN mới") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (errorMsg != null) {
                    Text(errorMsg!!, color = Color(0xFFC62828), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (hasExistingPin && !ParserUtil.verifyPin(context, oldPin)) {
                    errorMsg = "Mã PIN hiện tại không đúng!"
                    return@Button
                }
                if (newPin.length != 4) {
                    errorMsg = "Mã PIN phải gồm đúng 4 chữ số!"
                    return@Button
                }
                if (newPin != confirmPin) {
                    errorMsg = "Hai lần nhập mã PIN mới không khớp!"
                    return@Button
                }
                ParserUtil.setPin(context, newPin)
                Toast.makeText(context, "✅ Đã lưu mã PIN 4 số", Toast.LENGTH_SHORT).show()
                onDismiss()
            }) { Text("Lưu PIN") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (hasExistingPin) {
                    TextButton(onClick = {
                        if (!ParserUtil.verifyPin(context, oldPin)) {
                            errorMsg = "Nhập đúng mã PIN hiện tại để tắt!"
                            return@TextButton
                        }
                        ParserUtil.clearPin(context)
                        Toast.makeText(context, "Đã tắt khóa mã PIN", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    }) { Text("Tắt PIN", color = Color(0xFFC62828)) }
                }
                TextButton(onClick = onDismiss) { Text("Đóng") }
            }
        }
    )
}

@Composable
fun VerifyPinDialog(
    title: String,
    onSuccess: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var pinInput by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { if (it.length <= 4) pinInput = it.filter { c -> c.isDigit() } },
                    label = { Text("Nhập mã PIN 4 số") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (errorMsg != null) {
                    Text(errorMsg!!, color = Color(0xFFC62828), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (ParserUtil.verifyPin(context, pinInput)) {
                    onSuccess()
                } else {
                    errorMsg = "Sai mã PIN! Vui lòng thử lại."
                    pinInput = ""
                }
            }) { Text("Xác nhận") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Hủy") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupedTransactionTab(
    transactions: List<Transaction>,
    color: Color,
    onUpdate: (Transaction) -> Unit,
    onDelete: (Transaction) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedMonth by remember { mutableStateOf("Tất cả") }
    var previewImagePath by remember { mutableStateOf<String?>(null) }
    var editingTx by remember { mutableStateOf<Transaction?>(null) }
    var deletingTx by remember { mutableStateOf<Transaction?>(null) }

    val monthFmt = remember { SimpleDateFormat("MM/yyyy", Locale.getDefault()) }
    val availableMonths = remember(transactions) {
        transactions
            .sortedByDescending { it.timestamp }
            .map { monthFmt.format(Date(it.timestamp)) }
            .distinct()
    }

    val filteredTransactions = remember(transactions, searchQuery, selectedMonth) {
        val q = searchQuery.trim()
        transactions.filter { tx ->
            val matchMonth = selectedMonth == "Tất cả" || monthFmt.format(Date(tx.timestamp)) == selectedMonth
            if (!matchMonth) return@filter false
            if (q.isEmpty()) return@filter true
            val partner = ParserUtil.extractCounterparty(tx.rawContent, tx.type, tx.timestamp, tx.accountLast4)
            tx.rawContent.contains(q, ignoreCase = true) ||
                tx.accountLast4.contains(q, ignoreCase = true) ||
                tx.amount.toString().contains(q.replace(",", "").replace(".", "")) ||
                partner.name.contains(q, ignoreCase = true) ||
                partner.account.contains(q, ignoreCase = true)
        }
    }

    val grouped = filteredTransactions.groupBy { it.accountLast4 }

    Column(modifier = Modifier.fillMaxSize()) {
        // Thanh tìm kiếm & lọc tháng luôn hiển thị (kể cả khi kết quả lọc rỗng)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Tìm tên, STK, đuôi TK, số tiền...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Xóa tìm kiếm")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (availableMonths.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        FilterChip(
                            selected = selectedMonth == "Tất cả",
                            onClick = { selectedMonth = "Tất cả" },
                            label = { Text("Tất cả", maxLines = 1, fontWeight = if (selectedMonth == "Tất cả") FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(color),
                            border = highContrastChipBorder(selectedMonth == "Tất cả", color)
                        )
                    }
                    items(availableMonths, key = { it }) { m ->
                        FilterChip(
                            selected = selectedMonth == m,
                            onClick = { selectedMonth = m },
                            label = { Text(m, maxLines = 1, fontWeight = if (selectedMonth == m) FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(color),
                            border = highContrastChipBorder(selectedMonth == m, color)
                        )
                    }
                }
            }
        }

        if (filteredTransactions.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (transactions.isEmpty()) "Chưa có giao dịch nào trong kỳ này." else "Không tìm thấy giao dịch phù hợp.",
                    color = Color.Gray
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                grouped.forEach { (last4, items) ->
                    val groupTotal = items.sumOf { it.amount }
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("TK đuôi: *$last4", fontWeight = FontWeight.Bold)
                                Text(ParserUtil.formatVnd(groupTotal), color = color, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    items(items, key = { it.id }) { tx ->
                        val partnerInfo = remember(tx.id, tx.rawContent, tx.type, tx.timestamp, tx.accountLast4) {
                            ParserUtil.extractCounterparty(tx.rawContent, tx.type, tx.timestamp, tx.accountLast4)
                        }
                        val partnerLine = ParserUtil.formatCounterpartyNote(partnerInfo, tx.type)

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { if (tx.imagePath != null) previewImagePath = tx.imagePath }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(ParserUtil.formatVnd(tx.amount), color = color, fontWeight = FontWeight.SemiBold)
                                        Text(SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(tx.timestamp)), style = MaterialTheme.typography.bodySmall)
                                    }
                                    Text(
                                        partnerLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = color
                                    )
                                    Text(tx.rawContent, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                                    if (tx.imagePath != null) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            "📎 Đã lưu ảnh (Bấm để xem)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                IconButton(onClick = { editingTx = tx }) {
                                    Icon(Icons.Default.Edit, contentDescription = "Chỉnh sửa", tint = MaterialTheme.colorScheme.primary)
                                }
                                IconButton(onClick = { deletingTx = tx }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Xóa giao dịch", tint = Color(0xFFB71C1C))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (previewImagePath != null) {
        val bmp = remember(previewImagePath) { BitmapFactory.decodeFile(previewImagePath) }
        AlertDialog(
            onDismissRequest = { previewImagePath = null },
            title = { Text("Ảnh giao dịch đã lưu") },
            text = {
                if (bmp != null) {
                    Image(bitmap = bmp.asImageBitmap(), contentDescription = "Ảnh bill", modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp))
                } else {
                    Text("Không tìm thấy file ảnh.")
                }
            },
            confirmButton = { TextButton(onClick = { previewImagePath = null }) { Text("Đóng") } }
        )
    }

    if (deletingTx != null) {
        val tx = deletingTx!!
        AlertDialog(
            onDismissRequest = { deletingTx = null },
            title = { Text("Xác nhận xóa") },
            text = { Text("Bạn có chắc muốn xóa giao dịch ${ParserUtil.formatVnd(tx.amount)}?") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C)),
                    onClick = {
                        onDelete(tx)
                        deletingTx = null
                    }
                ) { Text("Xóa") }
            },
            dismissButton = {
                TextButton(onClick = { deletingTx = null }) { Text("Hủy") }
            }
        )
    }

    if (editingTx != null) {
        val tx = editingTx!!
        var type by remember(tx) { mutableStateOf(tx.type) }
        var amountStr by remember(tx) { mutableStateOf(tx.amount.toString()) }
        var last4Str by remember(tx) { mutableStateOf(tx.accountLast4) }
        var noteStr by remember(tx) { mutableStateOf(tx.rawContent) }

        AlertDialog(
            onDismissRequest = { editingTx = null },
            title = { Text("Chỉnh sửa giao dịch") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = type == "IN",
                            onClick = { type = "IN" },
                            label = { Text("Nhận tiền (+)", maxLines = 1, fontWeight = if (type == "IN") FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFF2E7D32)),
                            border = highContrastChipBorder(type == "IN", Color(0xFF2E7D32)),
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = type == "OUT",
                            onClick = { type = "OUT" },
                            label = { Text("Chuyển tiền (-)", maxLines = 1, fontWeight = if (type == "OUT") FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFFC62828)),
                            border = highContrastChipBorder(type == "OUT", Color(0xFFC62828)),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = amountStr,
                        onValueChange = { amountStr = it.filter { c -> c.isDigit() } },
                        label = { Text("Số tiền (VNĐ)") },
                        visualTransformation = ThousandSeparatorTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = last4Str,
                        onValueChange = { last4Str = it },
                        label = { Text("4 số đuôi TK") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = noteStr,
                        onValueChange = { noteStr = it },
                        label = { Text("Nội dung / Ghi chú") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val amt = amountStr.toLongOrNull() ?: tx.amount
                    if (amt > 0) {
                        onUpdate(tx.copy(type = type, amount = amt, accountLast4 = last4Str.ifBlank { "Khác" }, rawContent = noteStr))
                    }
                    editingTx = null
                }) { Text("Lưu thay đổi") }
            },
            dismissButton = {
                TextButton(onClick = { editingTx = null }) { Text("Hủy") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SummaryTab(
    db: AppDatabase,
    activeList: List<Transaction>,
    allList: List<Transaction>,
    periods: List<ClosingPeriod>,
    isUploadingNas: Boolean,
    onUploadNas: () -> Unit,
    onPeriodsChanged: (List<ClosingPeriod>) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var initialBalance by remember { mutableLongStateOf(ParserUtil.getInitialBalance(context)) }
    var showBalanceDialog by remember { mutableStateOf(false) }
    var showCloseDialog by remember { mutableStateOf(false) }
    var viewingPeriod by remember { mutableStateOf<ClosingPeriod?>(null) }
    var deletingPeriod by remember { mutableStateOf<ClosingPeriod?>(null) }
    var showDeleteAllPeriodsDialog by remember { mutableStateOf(false) }

    // Trạng thái xác thực PIN dùng chung
    var pendingPinAction by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    fun runWithPin(title: String, action: () -> Unit) {
        if (ParserUtil.hasPin(context)) {
            pendingPinAction = title to action
        } else {
            action()
        }
    }

    val dayFmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
    val monthFmt = SimpleDateFormat("MM/yyyy", Locale.getDefault())
    val todayStr = dayFmt.format(Date())
    val thisMonthStr = monthFmt.format(Date())

    val inDay = activeList.filter { it.type == "IN" && dayFmt.format(Date(it.timestamp)) == todayStr }.sumOf { it.amount }
    val inMonth = activeList.filter { it.type == "IN" && monthFmt.format(Date(it.timestamp)) == thisMonthStr }.sumOf { it.amount }
    val totalIn = activeList.filter { it.type == "IN" }.sumOf { it.amount }

    val outDay = activeList.filter { it.type == "OUT" && dayFmt.format(Date(it.timestamp)) == todayStr }.sumOf { it.amount }
    val outMonth = activeList.filter { it.type == "OUT" && monthFmt.format(Date(it.timestamp)) == thisMonthStr }.sumOf { it.amount }
    val totalOut = activeList.filter { it.type == "OUT" }.sumOf { it.amount }

    val currentBalance = (totalIn + initialBalance) - totalOut

    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("SỐ TIỀN CÒN LẠI", fontWeight = FontWeight.Bold)
                    Text(
                        ParserUtil.formatVnd(currentBalance),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (currentBalance >= 0) Color(0xFF1B5E20) else Color(0xFFC62828)
                    )
                    Text("Tiền điều chỉnh tay: ${ParserUtil.formatVnd(initialBalance)}", style = MaterialTheme.typography.bodySmall)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { runWithPin("Xác thực để điều chỉnh số dư") { showBalanceDialog = true } },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4527A0)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Điều chỉnh", maxLines = 1)
                        }
                        Button(
                            onClick = { showCloseDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE65100)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Chốt sổ", maxLines = 1)
                        }
                    }
                    Button(
                        enabled = !isUploadingNas,
                        onClick = onUploadNas,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1565C0)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isUploadingNas) "Đang đẩy lên NAS..." else "Đồng bộ lên NAS", maxLines = 1)
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("TIỀN NHẬN (+)", fontWeight = FontWeight.Bold, color = Color(0xFF2E7D32))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong ngày ($todayStr):")
                        Text("+${ParserUtil.formatVnd(inDay)}", color = Color(0xFF2E7D32))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong tháng ($thisMonthStr):")
                        Text("+${ParserUtil.formatVnd(inMonth)}", color = Color(0xFF2E7D32))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Tổng đã nhận:", fontWeight = FontWeight.SemiBold)
                        Text("+${ParserUtil.formatVnd(totalIn)}", fontWeight = FontWeight.SemiBold, color = Color(0xFF2E7D32))
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("TIỀN CHUYỂN RA (-)", fontWeight = FontWeight.Bold, color = Color(0xFFC62828))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong ngày ($todayStr):")
                        Text("-${ParserUtil.formatVnd(outDay)}", color = Color(0xFFC62828))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Trong tháng ($thisMonthStr):")
                        Text("-${ParserUtil.formatVnd(outMonth)}", color = Color(0xFFC62828))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Tổng đã chuyển ra:", fontWeight = FontWeight.SemiBold)
                        Text("-${ParserUtil.formatVnd(totalOut)}", fontWeight = FontWeight.SemiBold, color = Color(0xFFC62828))
                    }
                }
            }
        }

        if (periods.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Lịch sử đã chốt sổ", fontWeight = FontWeight.Bold)
                    TextButton(
                        onClick = { runWithPin("Xác thực để xóa tất cả lịch sử") { showDeleteAllPeriodsDialog = true } }
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = Color(0xFFC62828), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Xóa tất cả", color = Color(0xFFC62828), fontWeight = FontWeight.Bold)
                    }
                }
            }
            items(periods.reversed(), key = { it.id }) { p ->
                Card(modifier = Modifier.fillMaxWidth(), onClick = { viewingPeriod = p }) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(p.name, fontWeight = FontWeight.Bold)
                            Text("Nhận: +${ParserUtil.formatVnd(p.totalIn)} | Chuyển: -${ParserUtil.formatVnd(p.totalOut)}", style = MaterialTheme.typography.bodySmall)
                            Text("Còn lại khi chốt: ${ParserUtil.formatVnd(p.remainingBalance)}", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                        }
                        IconButton(onClick = { runWithPin("Xác thực để xóa kỳ chốt sổ") { deletingPeriod = p } }) {
                            Icon(Icons.Default.Delete, contentDescription = "Xóa kỳ chốt sổ", tint = Color(0xFFC62828))
                        }
                    }
                }
            }
        }
    }

    if (pendingPinAction != null) {
        val (title, action) = pendingPinAction!!
        VerifyPinDialog(
            title = title,
            onSuccess = {
                pendingPinAction = null
                action()
            },
            onDismiss = { pendingPinAction = null }
        )
    }

    if (showBalanceDialog) {
        var inputAmount by remember { mutableStateOf("") }
        var mode by remember { mutableIntStateOf(0) } // 0: Thêm, 1: Bớt, 2: Đặt lại
        val activeColor = when (mode) {
            0 -> Color(0xFF2E7D32)
            1 -> Color(0xFFC62828)
            else -> Color(0xFF4527A0)
        }

        AlertDialog(
            onDismissRequest = { showBalanceDialog = false },
            title = { Text("Điều chỉnh số dư") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Tiền điều chỉnh hiện tại: ${ParserUtil.formatVnd(initialBalance)}", style = MaterialTheme.typography.bodySmall)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = mode == 0,
                            onClick = { mode = 0 },
                            label = { Text("Thêm +", maxLines = 1, fontWeight = if (mode == 0) FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFF2E7D32)),
                            border = highContrastChipBorder(mode == 0, Color(0xFF2E7D32)),
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = mode == 1,
                            onClick = { mode = 1 },
                            label = { Text("Bớt -", maxLines = 1, fontWeight = if (mode == 1) FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFFC62828)),
                            border = highContrastChipBorder(mode == 1, Color(0xFFC62828)),
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = mode == 2,
                            onClick = { mode = 2 },
                            label = { Text("Đặt lại", maxLines = 1, fontWeight = if (mode == 2) FontWeight.Bold else FontWeight.Normal) },
                            colors = highContrastChipColors(Color(0xFF4527A0)),
                            border = highContrastChipBorder(mode == 2, Color(0xFF4527A0)),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = inputAmount,
                        onValueChange = { inputAmount = it.filter { c -> c.isDigit() } },
                        label = { Text("Số tiền (VNĐ)") },
                        visualTransformation = ThousandSeparatorTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = activeColor),
                    onClick = {
                        val value = inputAmount.toLongOrNull() ?: 0L
                        val newBalance = when (mode) {
                            0 -> initialBalance + value
                            1 -> initialBalance - value
                            else -> value
                        }
                        ParserUtil.setInitialBalance(context, newBalance)
                        initialBalance = newBalance
                        showBalanceDialog = false
                    }
                ) { Text("Lưu") }
            },
            dismissButton = { TextButton(onClick = { showBalanceDialog = false }) { Text("Hủy") } }
        )
    }

    if (showCloseDialog) {
        var periodName by remember { mutableStateOf("Tháng $thisMonthStr") }
        var carryOver by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showCloseDialog = false },
            title = { Text("Chốt sổ kỳ hiện tại") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Tab Nhận/Chuyển sẽ được làm trống để ghi kỳ mới. Dữ liệu cũ vẫn được lưu lại để xem và xuất Excel đa sheet.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = periodName,
                        onValueChange = { periodName = it },
                        label = { Text("Tên kỳ chốt sổ") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = carryOver, onCheckedChange = { carryOver = it })
                        Text("Chuyển số còn lại (${ParserUtil.formatVnd(currentBalance)}) sang đầu kỳ mới", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val newPeriod = ClosingPeriod(
                        id = System.currentTimeMillis().toString(),
                        name = periodName.ifBlank { "Kỳ $thisMonthStr" },
                        totalIn = totalIn,
                        totalOut = totalOut,
                        initialBalance = initialBalance,
                        remainingBalance = currentBalance,
                        closedAt = System.currentTimeMillis(),
                        txIds = activeList.map { it.id }
                    )
                    val updated = periods + newPeriod
                    ParserUtil.saveClosingPeriods(context, updated)
                    onPeriodsChanged(updated)

                    val nextInit = if (carryOver) currentBalance else 0L
                    ParserUtil.setInitialBalance(context, nextInit)
                    initialBalance = nextInit
                    showCloseDialog = false
                    Toast.makeText(context, "✅ Đã chốt sổ: ${newPeriod.name}", Toast.LENGTH_SHORT).show()
                }) { Text("Xác nhận chốt sổ") }
            },
            dismissButton = { TextButton(onClick = { showCloseDialog = false }) { Text("Hủy") } }
        )
    }

    if (deletingPeriod != null) {
        val p = deletingPeriod!!
        var deleteTxToo by remember(p) { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { deletingPeriod = null },
            title = { Text("Xóa kỳ: ${p.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Xóa sổ đã chốt này sẽ xóa luôn sheet của nó trong file Excel xuất ra.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = deleteTxToo, onCheckedChange = { deleteTxToo = it })
                        Text("Xóa vĩnh viễn cả giao dịch thuộc kỳ này", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    onClick = {
                        if (deleteTxToo) {
                            val toDelete = allList.filter { p.txIds.contains(it.id) }
                            scope.launch(Dispatchers.IO) {
                                toDelete.forEach {
                                    deleteImageIfExists(it.imagePath)
                                    db.transactionDao().delete(it)
                                }
                            }
                        }
                        val updated = periods.filterNot { it.id == p.id }
                        ParserUtil.saveClosingPeriods(context, updated)
                        onPeriodsChanged(updated)
                        deletingPeriod = null
                        Toast.makeText(context, "Đã xóa kỳ: ${p.name}", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("Xóa") }
            },
            dismissButton = { TextButton(onClick = { deletingPeriod = null }) { Text("Hủy") } }
        )
    }

    if (showDeleteAllPeriodsDialog) {
        var deleteTxToo by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showDeleteAllPeriodsDialog = false },
            title = { Text("Xóa tất cả lịch sử chốt sổ") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Toàn bộ ${periods.size} sổ đã chốt và các sheet tương ứng trong Excel sẽ bị xóa.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = deleteTxToo, onCheckedChange = { deleteTxToo = it })
                        Text("Xóa vĩnh viễn cả giao dịch thuộc các kỳ đó", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    onClick = {
                        if (deleteTxToo) {
                            val allClosedIds = periods.flatMap { it.txIds }.toSet()
                            val toDelete = allList.filter { allClosedIds.contains(it.id) }
                            scope.launch(Dispatchers.IO) {
                                toDelete.forEach {
                                    deleteImageIfExists(it.imagePath)
                                    db.transactionDao().delete(it)
                                }
                            }
                        }
                        ParserUtil.saveClosingPeriods(context, emptyList())
                        onPeriodsChanged(emptyList())
                        showDeleteAllPeriodsDialog = false
                        Toast.makeText(context, "Đã xóa toàn bộ lịch sử chốt sổ", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("Xóa tất cả") }
            },
            dismissButton = { TextButton(onClick = { showDeleteAllPeriodsDialog = false }) { Text("Hủy") } }
        )
    }

    if (viewingPeriod != null) {
        val p = viewingPeriod!!
        val pTx = allList.filter { p.txIds.contains(it.id) }
        AlertDialog(
            onDismissRequest = { viewingPeriod = null },
            title = { Text("Chi tiết: ${p.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Tổng nhận: +${ParserUtil.formatVnd(p.totalIn)}", color = Color(0xFF2E7D32))
                    Text("Tổng chuyển: -${ParserUtil.formatVnd(p.totalOut)}", color = Color(0xFFC62828))
                    Text("Số dư điều chỉnh đầu kỳ: ${ParserUtil.formatVnd(p.initialBalance)}")
                    Text("Còn lại khi chốt: ${ParserUtil.formatVnd(p.remainingBalance)}", fontWeight = FontWeight.Bold)
                    Text("Số giao dịch: ${pTx.size}", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { viewingPeriod = null }) { Text("Đóng") } }
        )
    }
}

@Composable
fun BankSelectorDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val pm = context.packageManager
    var searchQuery by remember { mutableStateOf("") }
    var allowed by remember { mutableStateOf(ParserUtil.getAllowedBanks(context)) }

    val allApps = remember {
        pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { app -> Triple(app.packageName, pm.getApplicationLabel(app).toString(), app) }
    }

    val filteredSortedApps = remember(searchQuery, allowed) {
        allApps
            .filter { it.second.contains(searchQuery, ignoreCase = true) || it.first.contains(searchQuery, ignoreCase = true) }
            .sortedWith(compareByDescending<Triple<String, String, ApplicationInfo>> { allowed.contains(it.first) }.thenBy { it.second })
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Chọn app ngân hàng đọc thông báo") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Tìm tên app (VD: HDBank, MB, VCB...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(modifier = Modifier.height(320.dp)) {
                    items(filteredSortedApps, key = { it.first }) { (pkg, label, appInfo) ->
                        val checked = allowed.contains(pkg)
                        val iconBmp = remember(pkg) {
                            try {
                                val drawable = pm.getApplicationIcon(appInfo)
                                val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                                val canvas = Canvas(bmp)
                                drawable.setBounds(0, 0, canvas.width, canvas.height)
                                drawable.draw(canvas)
                                bmp.asImageBitmap()
                            } catch (_: Exception) { null }
                        }
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = {
                                ParserUtil.toggleBank(context, pkg, it)
                                allowed = ParserUtil.getAllowedBanks(context)
                            })
                            if (iconBmp != null) {
                                Image(bitmap = iconBmp, contentDescription = label, modifier = Modifier.size(32.dp))
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(label, maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Xong") } }
    )
}
