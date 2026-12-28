package com.andy.moneytracker

import androidx.core.content.FileProvider
import java.io.File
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.andy.moneytracker.data.AppDatabase
import com.andy.moneytracker.data.Transaction
import com.andy.moneytracker.util.ExcelExporter
import com.andy.moneytracker.util.ParserUtil
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.*

data class PendingCameraTx(
    val bitmap: Bitmap,
    val hash: String,
    val rawText: String,
    val type: String,
    val amount: Long,
    val accountLast4: String,
    val timestamp: Long? = null
)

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
                    onProcessCameraUri = { uri -> processCameraUri(uri) } // <<< ĐÃ SỬA: Xóa hàm lồng bên trong đây >>>
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSharedImage(intent)
    }

    private fun handleSharedImage(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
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
                    db.transactionDao().insert(
                        Transaction(
                            type = parsed.type,
                            amount = parsed.amount,
                            accountLast4 = parsed.accountLast4,
                            bankPackage = "OCR_IMAGE",
                            rawContent = result.text,
                            source = source,
                            imageHash = hash,
                            imagePath = savedPath,
                            timestamp = parsed.timestamp ?: System.currentTimeMillis()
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

    // <<< ĐÃ DI CHUYỂN RA ĐÂY: Đặt ngang hàng với processImageUri >>>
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

                // Đọc ảnh full độ phân giải từ file URI cho ML Kit OCR
                val image = InputImage.fromFilePath(this@MainActivity, uri)
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val result = recognizer.process(image).await()
                val parsed = ParserUtil.parseText(result.text)

                // Tạo bitmap để hiển thị trong hộp thoại kiểm tra trước khi lưu
                val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                if (bitmap != null) {
                    withContext(Dispatchers.Main) {
                        pendingCameraTx.value = PendingCameraTx(
                            bitmap = bitmap,
                            hash = hash,
                            rawText = result.text,
                            type = parsed?.type ?: "OUT",
                            amount = parsed?.amount ?: 0L,
                            accountLast4 = parsed?.accountLast4 ?: "Khác",
                            timestamp = parsed?.timestamp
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

    private fun processBitmapForPreview(bitmap: Bitmap) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                val hash = ParserUtil.computeSha256(ByteArrayInputStream(stream.toByteArray()))

                if (db.transactionDao().isImageHashExists(hash)) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "⚠️ Ảnh chụp bị trùng!", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val image = InputImage.fromBitmap(bitmap, 0)
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val result = recognizer.process(image).await()
                val parsed = ParserUtil.parseText(result.text)

                withContext(Dispatchers.Main) {
                    pendingCameraTx.value = PendingCameraTx(
                        bitmap = bitmap,
                        hash = hash,
                        rawText = result.text,
                        type = parsed?.type ?: "OUT",
                        amount = parsed?.amount ?: 0L,
                        accountLast4 = parsed?.accountLast4 ?: "Khác",
                        timestamp = parsed?.timestamp
                    )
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
            db.transactionDao().insert(
                Transaction(
                    type = pending.type,
                    amount = pending.amount,
                    accountLast4 = pending.accountLast4,
                    bankPackage = "CAMERA_OCR",
                    rawContent = pending.rawText,
                    source = "CAMERA",
                    imageHash = pending.hash,
                    imagePath = savedPath,
                    timestamp = pending.timestamp ?: System.currentTimeMillis()
                )
            )
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "✅ Đã xác nhận & lưu: ${ParserUtil.formatVnd(pending.amount)}", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    db: AppDatabase,
    pendingTx: PendingCameraTx?,
    onConfirmPending: (PendingCameraTx) -> Unit,
    onDismissPending: () -> Unit,
    onProcessImageUri: (Uri) -> Unit,
    onProcessCameraUri: (Uri) -> Unit // <<< ĐÃ SỬA: Đổi từ onProcessBitmap sang onProcessCameraUri >>>
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }
    var showBankDialog by remember { mutableStateOf(false) }

    val inList by db.transactionDao().getByType("IN").collectAsState(initial = emptyList())
    val outList by db.transactionDao().getByType("OUT").collectAsState(initial = emptyList())
    val allList by db.transactionDao().getAll().collectAsState(initial = emptyList())

    val pickImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onProcessImageUri(it) }
    }

    // <<< ĐÃ SỬA: Dùng TakePicture() lấy ảnh full độ phân giải >>>
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) {
            tempCameraUri?.let { onProcessCameraUri(it) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Quản lý Chi Tiêu") },
                actions = {
                    IconButton(onClick = { ExcelExporter.exportTransactions(context, allList) }) {
                        Icon(Icons.Default.FileDownload, contentDescription = "Xuất Excel (.xlsx)")
                    }
                    IconButton(onClick = { pickImageLauncher.launch("image/*") }) {
                        Icon(Icons.Default.Image, contentDescription = "Chọn ảnh bill")
                    }
                    // <<< ĐÃ SỬA: Tạo file tạm qua FileProvider rồi mở Camera >>>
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
            )
        },
        bottomBar = {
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
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when (selectedTab) {
                0 -> GroupedTransactionTab(
                    transactions = inList,
                    color = Color(0xFF2E7D32),
                    onUpdate = { tx -> scope.launch(Dispatchers.IO) { db.transactionDao().update(tx) } },
                    onDelete = { tx -> scope.launch(Dispatchers.IO) { db.transactionDao().delete(tx) } }
                )
                1 -> GroupedTransactionTab(
                    transactions = outList,
                    color = Color(0xFFC62828),
                    onUpdate = { tx -> scope.launch(Dispatchers.IO) { db.transactionDao().update(tx) } },
                    onDelete = { tx -> scope.launch(Dispatchers.IO) { db.transactionDao().delete(tx) } }
                )
                2 -> SummaryTab(allList)
            }
        }
    }

    if (showBankDialog) {
        BankSelectorDialog(onDismiss = { showBankDialog = false })
    }

    if (pendingTx != null) {
        var amountStr by remember(pendingTx) { mutableStateOf(if (pendingTx.amount > 0) pendingTx.amount.toString() else "") }
        var last4Str by remember(pendingTx) { mutableStateOf(pendingTx.accountLast4) }
        var type by remember(pendingTx) { mutableStateOf(pendingTx.type) }

        AlertDialog(
            onDismissRequest = onDismissPending,
            title = { Text("Kiểm tra ảnh chụp") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Image(
                        bitmap = pendingTx.bitmap.asImageBitmap(),
                        contentDescription = "Ảnh vừa chụp",
                        modifier = Modifier.fillMaxWidth().height(180.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = type == "IN",
                            onClick = { type = "IN" },
                            label = { Text("Nhận tiền (+)", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = type == "OUT",
                            onClick = { type = "OUT" },
                            label = { Text("Chuyển tiền (-)", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = amountStr,
                        onValueChange = { amountStr = it.filter { c -> c.isDigit() } },
                        label = { Text("Số tiền (VNĐ)") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = last4Str,
                        onValueChange = { last4Str = it },
                        label = { Text("4 số đuôi TK") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val amt = amountStr.toLongOrNull() ?: 0L
                    if (amt > 0) {
                        onConfirmPending(pendingTx.copy(type = type, amount = amt, accountLast4 = last4Str.ifBlank { "Khác" }))
                    }
                }) { Text("Xác nhận lưu") }
            },
            dismissButton = {
                TextButton(onClick = onDismissPending) { Text("Hủy / Chụp lại") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupedTransactionTab(
    transactions: List<Transaction>,
    color: Color,
    onUpdate: (Transaction) -> Unit,
    onDelete: (Transaction) -> Unit
) {
    val grouped = transactions.groupBy { it.accountLast4 }
    var previewImagePath by remember { mutableStateOf<String?>(null) }
    var editingTx by remember { mutableStateOf<Transaction?>(null) }

    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                Text(SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(tx.timestamp)), style = MaterialTheme.typography.bodySmall)
                            }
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
                            Icon(
                                Icons.Default.Edit,
                                contentDescription = "Chỉnh sửa",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        IconButton(onClick = { onDelete(tx) }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Xóa giao dịch",
                                tint = Color(0xFFB71C1C)
                            )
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
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Ảnh bill",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
                    )
                } else {
                    Text("Không tìm thấy file ảnh.")
                }
            },
            confirmButton = { TextButton(onClick = { previewImagePath = null }) { Text("Đóng") } }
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = type == "IN",
                            onClick = { type = "IN" },
                            label = { Text("Nhận tiền (+)", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = type == "OUT",
                            onClick = { type = "OUT" },
                            label = { Text("Chuyển tiền (-)", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = amountStr,
                        onValueChange = { amountStr = it.filter { c -> c.isDigit() } },
                        label = { Text("Số tiền (VNĐ)") },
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
                        onUpdate(
                            tx.copy(
                                type = type,
                                amount = amt,
                                accountLast4 = last4Str.ifBlank { "Khác" },
                                rawContent = noteStr
                            )
                        )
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

@Composable
fun SummaryTab(all: List<Transaction>) {
    val context = LocalContext.current
    var initialBalance by remember { mutableLongStateOf(ParserUtil.getInitialBalance(context)) }
    var showBalanceDialog by remember { mutableStateOf(false) }

    val dayFmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
    val monthFmt = SimpleDateFormat("MM/yyyy", Locale.getDefault())
    val yearFmt = SimpleDateFormat("yyyy", Locale.getDefault())

    val currentYear = yearFmt.format(Date())
    val byDay = all.groupBy { dayFmt.format(Date(it.timestamp)) }
    val byMonth = all.groupBy { monthFmt.format(Date(it.timestamp)) }

    // Tính tổng toàn bộ giao dịch để ra số tiền hiện có
    val totalInAll = all.filter { it.type == "IN" }.sumOf { it.amount }
    val totalOutAll = all.filter { it.type == "OUT" }.sumOf { it.amount }
    val currentBalance = (totalInAll + initialBalance) - totalOutAll

    val yearIn = all.filter { yearFmt.format(Date(it.timestamp)) == currentYear && it.type == "IN" }.sumOf { it.amount }
    val yearOut = all.filter { yearFmt.format(Date(it.timestamp)) == currentYear && it.type == "OUT" }.sumOf { it.amount }

    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("SỐ TIỀN HIỆN CÓ", fontWeight = FontWeight.Bold)
                        FilledTonalButton(onClick = { showBalanceDialog = true }) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Thêm tiền có sẵn")
                        }
                    }
                    Text(
                        ParserUtil.formatVnd(currentBalance),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (currentBalance >= 0) Color(0xFF1B5E20) else Color(0xFFC62828)
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("Tiền có sẵn: ${ParserUtil.formatVnd(initialBalance)}", style = MaterialTheme.typography.bodySmall)
                    Text("Tổng tiền nhận: +${ParserUtil.formatVnd(totalInAll)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF2E7D32))
                    Text("Tổng tiền chuyển: -${ParserUtil.formatVnd(totalOutAll)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFFC62828))
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("TỔNG KẾT NĂM $currentYear", fontWeight = FontWeight.Bold)
                    Text("Tổng nhận: +${ParserUtil.formatVnd(yearIn)}", color = Color(0xFF2E7D32))
                    Text("Tổng chuyển: -${ParserUtil.formatVnd(yearOut)}", color = Color(0xFFC62828))
                }
            }
        }
        item { Text("Tổng kết theo tháng (12 tháng)", fontWeight = FontWeight.Bold) }
        items(byMonth.entries.toList()) { (month, list) ->
            val mIn = list.filter { it.type == "IN" }.sumOf { it.amount }
            val mOut = list.filter { it.type == "OUT" }.sumOf { it.amount }
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Tháng $month", fontWeight = FontWeight.Medium)
                    Column(horizontalAlignment = Alignment.End) {
                        Text("+${ParserUtil.formatVnd(mIn)}", color = Color(0xFF2E7D32))
                        Text("-${ParserUtil.formatVnd(mOut)}", color = Color(0xFFC62828))
                    }
                }
            }
        }
        item { Text("Chi tiết theo ngày", fontWeight = FontWeight.Bold) }
        items(byDay.entries.toList()) { (day, list) ->
            val dIn = list.filter { it.type == "IN" }.sumOf { it.amount }
            val dOut = list.filter { it.type == "OUT" }.sumOf { it.amount }
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(day)
                    Text("+${ParserUtil.formatVnd(dIn)} | -${ParserUtil.formatVnd(dOut)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    if (showBalanceDialog) {
        var inputAmount by remember { mutableStateOf("") }
        var isAddMode by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showBalanceDialog = false },
            title = { Text("Tiền có sẵn") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Hiện đang cài: ${ParserUtil.formatVnd(initialBalance)}", style = MaterialTheme.typography.bodySmall)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = isAddMode,
                            onClick = { isAddMode = true },
                            label = { Text("Cộng thêm (+)", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = !isAddMode,
                            onClick = { isAddMode = false },
                            label = { Text("Đặt lại mới", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = inputAmount,
                        onValueChange = { inputAmount = it.filter { c -> c.isDigit() } },
                        label = { Text("Số tiền (VNĐ)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val value = inputAmount.toLongOrNull() ?: 0L
                    val newBalance = if (isAddMode) initialBalance + value else value
                    ParserUtil.setInitialBalance(context, newBalance)
                    initialBalance = newBalance
                    showBalanceDialog = false
                }) { Text("Lưu") }
            },
            dismissButton = {
                TextButton(onClick = { showBalanceDialog = false }) { Text("Hủy") }
            }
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
                            } catch (e: Exception) {
                                null
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = checked, onCheckedChange = {
                                ParserUtil.toggleBank(context, pkg, it)
                                allowed = ParserUtil.getAllowedBanks(context)
                            })
                            if (iconBmp != null) {
                                Image(
                                    bitmap = iconBmp,
                                    contentDescription = label,
                                    modifier = Modifier.size(32.dp)
                                )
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