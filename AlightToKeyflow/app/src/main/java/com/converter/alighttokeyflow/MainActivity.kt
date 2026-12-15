package com.converter.alighttokeyflow

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.converter.alighttokeyflow.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedXmlUri: Uri? = null
    private var selectedFileName: String = "converted_project"

    private val openXmlLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedXmlUri = uri
            selectedFileName = queryFileName(uri).removeSuffix(".xml").ifBlank { "converted_project" }
            binding.tvSelectedFile.text = "File dipilih: $selectedFileName.xml"
            binding.btnConvert.isEnabled = true
            binding.tvLog.text = "Siap mengonversi $selectedFileName.xml ke format Keyflow (.kf)."
        }
    }

    private val createKfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { outputUri ->
        val inputUri = selectedXmlUri ?: return@registerForActivityResult
        if (outputUri == null) return@registerForActivityResult
        runConversion(inputUri, outputUri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnPickXml.setOnClickListener {
            openXmlLauncher.launch(arrayOf("text/xml", "application/xml", "*/*"))
        }

        binding.btnConvert.setOnClickListener {
            createKfLauncher.launch("$selectedFileName.kf")
        }
    }

    private fun runConversion(inputUri: Uri, outputUri: Uri) {
        binding.btnConvert.isEnabled = false
        binding.tvLog.text = "Sedang mengonversi..."

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(inputUri)?.use { input ->
                        contentResolver.openOutputStream(outputUri)?.use { output ->
                            AlightToKeyflowConverter.convert(input, output)
                        } ?: error("Gagal membuka file output.")
                    } ?: error("Gagal membaca file XML input.")
                }
            }

            binding.btnConvert.isEnabled = true
            result.onSuccess { report ->
                val sb = StringBuilder()
                sb.appendLine("=== KONVERSI BERHASIL ===")
                sb.appendLine("Proyek   : ${report.projectName}")
                sb.appendLine("Kanvas   : ${report.width}x${report.height} @ ${report.fps} fps")
                sb.appendLine("Durasi   : ${report.totalTimeMs} ms")
                sb.appendLine("Layer    : ${report.layerCount}")
                sb.appendLine("Efek OK  : ${report.mappedEffectsCount}")
                if (report.unmappedEffects.isNotEmpty()) {
                    sb.appendLine("\nEfek belum terpetakan (${report.unmappedEffects.size}):")
                    report.unmappedEffects.take(15).forEach { sb.appendLine("- $it") }
                    if (report.unmappedEffects.size > 15) {
                        sb.appendLine("... dan ${report.unmappedEffects.size - 15} lainnya")
                    }
                }
                if (report.warnings.isNotEmpty()) {
                    sb.appendLine("\nCatatan:")
                    report.warnings.forEach { sb.appendLine("- $it") }
                }
                binding.tvLog.text = sb.toString()
            }.onFailure { err ->
                binding.tvLog.text = "GAGAL KONVERSI:\n${err.message}\n${err.stackTraceToString().take(500)}"
            }
        }
    }

    private fun queryFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx) ?: "project"
            }
        }
        return "project"
    }
}
