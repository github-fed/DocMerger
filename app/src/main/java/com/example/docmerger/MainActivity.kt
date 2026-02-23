package com.example.docmerger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

// --- Data Models ---
data class FileItem(
    val id: String = UUID.randomUUID().toString(),
    val uri: Uri,
    val name: String,
    val type: FileType,
    val size: String,
    val sizeBytes: Long
)

enum class FileType { IMAGE, PDF }

// --- Helper Objects ---
object FileUtils {
    fun getFileDetails(context: Context, uri: Uri): FileItem? {
        var name = "Unknown"
        var sizeStr = "0 B"
        var sizeBytes = 0L

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                name = cursor.getString(nameIndex) ?: "Unknown"
                sizeBytes = cursor.getLong(sizeIndex)
                sizeStr = formatSize(sizeBytes)
            }
        }

        // Strict type detection
        val type = when {
            name.endsWith(".jpg", true) ||
                    name.endsWith(".jpeg", true) ||
                    name.endsWith(".png", true) -> FileType.IMAGE
            name.endsWith(".pdf", true) -> FileType.PDF
            else -> return null // Filter out unsupported types
        }

        return FileItem(uri = uri, name = name, type = type, size = sizeStr, sizeBytes = sizeBytes)
    }

    private fun formatSize(size: Long): String {
        if (size <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt()
        return String.format("%.1f %s", size / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }
}

object PdfEngine {
    suspend fun generatePdf(context: Context, files: List<FileItem>, onProgress: (Int, String) -> Unit): ByteArray? {
        return withContext(Dispatchers.IO) {
            val doc = PdfDocument()

            try {
                files.forEachIndexed { index, file ->
                    val progress = ((index.toFloat() / files.size) * 80).toInt()
                    onProgress(progress, "Processing ${file.name}...")

                    if (file.type == FileType.IMAGE) {
                        processImage(context, file.uri, doc)
                    } else if (file.type == FileType.PDF) {
                        processPdf(context, file.uri, doc)
                    }
                }

                onProgress(90, "Finalizing PDF...")
                val outStream = java.io.ByteArrayOutputStream()
                doc.writeTo(outStream)
                doc.close()
                outStream.toByteArray()

            } catch (e: Exception) {
                e.printStackTrace()
                doc.close()
                null
            }
        }
    }

    private fun processImage(context: Context, uri: Uri, doc: PdfDocument) {
        val inputStream = context.contentResolver.openInputStream(uri)
        val bitmap = BitmapFactory.decodeStream(inputStream)
        inputStream?.close()

        if (bitmap != null) {
            // Use the bitmap's original dimensions for the PDF page to preserve quality
            val pageInfo = PdfDocument.PageInfo.Builder(bitmap.width, bitmap.height, doc.pages.size + 1).create()
            val page = doc.startPage(pageInfo)
            
            // Draw image at 1:1 scale to the canvas to avoid pixelation from downsampling
            page.canvas.drawBitmap(bitmap, 0f, 0f, null)

            doc.finishPage(page)
            bitmap.recycle()
        }
    }

    private fun processPdf(context: Context, uri: Uri, doc: PdfDocument) {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return
        val renderer = PdfRenderer(pfd)

        for (i in 0 until renderer.pageCount) {
            val page = renderer.openPage(i)

            // Render at a higher resolution (3x) to avoid pixelation in the merged document
            val scale = 3
            val width = page.width * scale
            val height = page.height * scale
            
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            
            val matrix = Matrix()
            matrix.postScale(scale.toFloat(), scale.toFloat())
            
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

            val newPageInfo = PdfDocument.PageInfo.Builder(width, height, doc.pages.size + 1).create()
            val newPage = doc.startPage(newPageInfo)
            
            // Draw the high-res bitmap to the new PDF page
            newPage.canvas.drawBitmap(bitmap, 0f, 0f, null)
            doc.finishPage(newPage)

            bitmap.recycle()
            page.close()
        }

        renderer.close()
        pfd.close()
    }
}

// --- Main Activity ---
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF4F46E5), // Indigo-600
                    onPrimary = Color.White,
                    background = Color(0xFFF8FAFC), // Slate-50
                    surface = Color.White,
                    onSurface = Color(0xFF0F172A) // Slate-900
                )
            ) {
                DocMergerApp()
            }
        }
    }
}

// --- Main Application Logic ---
@Composable
fun DocMergerApp() {
    val context = LocalContext.current
    var currentScreen by remember { mutableStateOf("home") }
    val files = remember { mutableStateListOf<FileItem>() }
    var processingStep by remember { mutableIntStateOf(0) }
    var processStatus by remember { mutableStateOf("Initializing...") }
    var generatedPdfData by remember { mutableStateOf<ByteArray?>(null) }
    var fileName by remember { mutableStateOf("Merged_Document") }
    val scope = rememberCoroutineScope()

    // Updated Launcher: Restrict to Images and PDF
    val pickFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val newFiles = uris.mapNotNull { FileUtils.getFileDetails(context, it) }

            if (newFiles.isEmpty()) {
                Toast.makeText(context, "Only JPG, PNG & PDF supported", Toast.LENGTH_SHORT).show()
            } else {
                files.addAll(newFiles)
                currentScreen = "selection"
            }
        }
    }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        uri?.let { destinationUri ->
            scope.launch(Dispatchers.IO) {
                generatedPdfData?.let { data ->
                    context.contentResolver.openOutputStream(destinationUri)?.use { it.write(data) }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "PDF Saved Successfully!", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    fun addFiles() {
        // Request specific MIME types
        pickFilesLauncher.launch(arrayOf("image/jpeg", "image/png", "application/pdf"))
    }

    fun removeFile(id: String) {
        files.removeAll { it.id == id }
        if (files.isEmpty()) currentScreen = "home"
    }

    fun moveFile(index: Int, direction: Int) {
        val newIndex = index + direction
        if (newIndex in 0 until files.size) {
            val item = files.removeAt(index)
            files.add(newIndex, item)
        }
    }

    fun startProcessing() {
        currentScreen = "processing"
        processingStep = 0

        scope.launch {
            val pdfBytes = PdfEngine.generatePdf(context, files) { step, status ->
                processingStep = step
                processStatus = status
            }

            delay(500)
            if (pdfBytes != null) {
                generatedPdfData = pdfBytes
                currentScreen = "result"
            } else {
                currentScreen = "selection"
                Toast.makeText(context, "Error generating PDF", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun resetApp() {
        files.clear()
        processingStep = 0
        generatedPdfData = null
        fileName = "Merged_Document"
        currentScreen = "home"
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        color = MaterialTheme.colorScheme.background
    ) {
        when (currentScreen) {
            "home" -> HomeScreen(onStartMerge = { addFiles() })
            "selection" -> SelectionScreen(
                files = files,
                onAddMore = { addFiles() },
                onRemove = { removeFile(it) },
                onMove = { idx, dir -> moveFile(idx, dir) },
                onMerge = { startProcessing() },
                onBack = { currentScreen = "home" }
            )
            "processing" -> ProcessingScreen(
                step = processingStep,
                status = processStatus,
                files = files
            )
            "result" -> ResultScreen(
                fileCount = files.size,
                totalSize = generatedPdfData?.size?.toLong() ?: 0L,
                fileName = fileName,
                onNameChange = { fileName = it },
                onSave = { saveFileLauncher.launch("$fileName.pdf") },
                onReset = { resetApp() }
            )
        }
    }
}

// --- Screens ---

@Composable
fun HomeScreen(onStartMerge: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .navigationBarsPadding()
    ) {
        Text("Merge your\nfiles", fontSize = 32.sp, fontWeight = FontWeight.Bold, lineHeight = 40.sp, color = Color(0xFF0F172A))
        Text("Combine Images (JPG/PNG) & PDFs into one document.", color = Color.Gray, modifier = Modifier.padding(top = 8.dp))

        Spacer(modifier = Modifier.height(32.dp))

        Card(
            onClick = onStartMerge,
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            modifier = Modifier.fillMaxWidth().height(200.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier.size(64.dp).background(Color.White.copy(alpha = 0.2f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Add, "Add", tint = Color.White, modifier = Modifier.size(32.dp))
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text("Select Files", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)

                Row(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Image, null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(16.dp))
                    Icon(Icons.Outlined.PictureAsPdf, null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(16.dp))
                }
            }
        }

        Spacer(modifier = Modifier.height(40.dp))
        Text("SUPPORTED FORMATS", style = MaterialTheme.typography.labelMedium, color = Color.Gray)
        Spacer(modifier = Modifier.height(16.dp))

        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).background(Color.White, RoundedCornerShape(16.dp)).border(1.dp, Color(0xFFF1F5F9), RoundedCornerShape(16.dp)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(40.dp).background(Color(0xFFFEF2F2), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.PictureAsPdf, null, tint = Color.Red)
            }
            Text("PDF Documents", modifier = Modifier.padding(start = 16.dp), fontWeight = FontWeight.Medium)
        }
        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).background(Color.White, RoundedCornerShape(16.dp)).border(1.dp, Color(0xFFF1F5F9), RoundedCornerShape(16.dp)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(40.dp).background(Color(0xFFF3E8FF), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Image, null, tint = Color(0xFFA855F7))
            }
            Text("Images (JPG, PNG)", modifier = Modifier.padding(start = 16.dp), fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
fun SelectionScreen(
    files: List<FileItem>,
    onAddMore: () -> Unit,
    onRemove: (String) -> Unit,
    onMove: (Int, Int) -> Unit,
    onMerge: () -> Unit,
    onBack: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().background(Color.White).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ChevronLeft, "Back") }
            Text("Selected Files (${files.size})", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }

        LazyColumn(
            modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 16.dp, bottom = 100.dp)
        ) {
            itemsIndexed(files) { index, file ->
                FileListItem(file, index, files.size, onRemove, onMove)
            }
            item {
                OutlinedButton(
                    onClick = onAddMore,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(56.dp),
                    shape = RoundedCornerShape(16.dp),
                    border = androidx.compose.foundation.BorderStroke(2.dp, Color.LightGray)
                ) {
                    Icon(Icons.Default.Add, null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Add Images or PDFs", color = Color.Gray)
                }
            }
        }

        Box(
            modifier = Modifier
                .navigationBarsPadding()
                .padding(16.dp)
        ) {
            Button(
                onClick = onMerge,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text("Merge to PDF", fontSize = 16.sp)
                Spacer(modifier = Modifier.width(8.dp))
                Icon(Icons.Default.ArrowDownward, null)
            }
        }
    }
}

@Composable
fun FileListItem(file: FileItem, index: Int, totalCount: Int, onRemove: (String) -> Unit, onMove: (Int, Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(16.dp)).border(1.dp, Color(0xFFF1F5F9), RoundedCornerShape(16.dp)).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(40.dp).background(Color(0xFFF8FAFC), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            when (file.type) {
                FileType.IMAGE -> Icon(Icons.Outlined.Image, null, tint = Color(0xFFA855F7))
                FileType.PDF -> Icon(Icons.Outlined.PictureAsPdf, null, tint = Color.Red)
            }
        }

        Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1)
            Text("${file.type} • ${file.size}", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
        }

        Column {
            if (index > 0) {
                IconButton(onClick = { onMove(index, -1) }, modifier = Modifier.size(24.dp)) { Icon(Icons.Default.KeyboardArrowUp, null, tint = Color.Gray) }
            }
            if (index < totalCount - 1) {
                IconButton(onClick = { onMove(index, 1) }, modifier = Modifier.size(24.dp)) { Icon(Icons.Default.KeyboardArrowDown, null, tint = Color.Gray) }
            }
        }

        IconButton(onClick = { onRemove(file.id) }) { Icon(Icons.Default.Close, null, tint = Color.LightGray) }
    }
}

@Composable
fun ProcessingScreen(step: Int, status: String, files: List<FileItem>) {
    Column(
        modifier = Modifier.fillMaxSize().background(Color.White),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(150.dp)) {
            CircularProgressIndicator(progress = { step / 100f }, modifier = Modifier.fillMaxSize(), strokeWidth = 8.dp, color = MaterialTheme.colorScheme.primary)
            Text("$step%", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(modifier = Modifier.height(32.dp))
        Text("Generating PDF...", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(status, color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
        Spacer(modifier = Modifier.height(48.dp))
        Column(modifier = Modifier.width(250.dp)) {
            LinearProgressIndicator(progress = { step / 100f }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun ResultScreen(
    fileCount: Int,
    totalSize: Long,
    fileName: String,
    onNameChange: (String) -> Unit,
    onSave: () -> Unit,
    onReset: () -> Unit
) {
    val sizeStr = remember(totalSize) {
        val units = arrayOf("B", "KB", "MB")
        val digitGroups = (Math.log10(totalSize.toDouble()) / Math.log10(1024.0)).toInt().coerceAtMost(2)
        String.format("%.1f %s", totalSize / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp)
            .background(Color.White)
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box(modifier = Modifier.size(100.dp).background(Color(0xFFDCFCE7), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Check, null, tint = Color(0xFF16A34A), modifier = Modifier.size(48.dp))
            }
            Spacer(modifier = Modifier.height(24.dp))
            Text("PDF Generated!", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("Your files have been processed.", textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
            Spacer(modifier = Modifier.height(32.dp))

            OutlinedTextField(
                value = fileName,
                onValueChange = onNameChange,
                label = { Text("Document Name") },
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = { Text(".pdf", modifier = Modifier.padding(end = 12.dp)) },
                shape = RoundedCornerShape(16.dp),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(modifier = Modifier.fillMaxWidth().background(Color(0xFFF8FAFC), RoundedCornerShape(16.dp)).border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(16.dp)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(48.dp).background(Color(0xFFFEE2E2), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.PictureAsPdf, null, tint = Color.Red)
                }
                Column(modifier = Modifier.padding(start = 16.dp)) {
                    Text("$fileName.pdf", fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("$sizeStr • $fileCount Files Merged", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
            Spacer(modifier = Modifier.height(32.dp))
            Button(onClick = onSave, modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(16.dp)) {
                Icon(Icons.Default.Download, null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Save to Device")
            }
        }
        TextButton(
            onClick = onReset,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 16.dp)
        ) {
            Text("Start Over", color = Color.Gray)
        }
    }
}
