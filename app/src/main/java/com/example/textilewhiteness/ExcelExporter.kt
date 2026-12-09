package com.example.textilewhiteness

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MeasurementRecord(
    val id: Int,
    val timestamp: String,
    val sampleName: String,
    val format: String,
    val cieWhiteness: Double,
    val yLuminance: Double,
    val xCoord: Double,
    val yCoord: Double
)

object ExcelExporter {

    fun exportToExcel(context: Context, records: List<MeasurementRecord>) {
        if (records.isEmpty()) {
            Toast.makeText(context, "Нет данных для экспорта", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val header = listOf(
                "№", "Дата и время", "Образец", "Формат",
                "Белизна CIE (%)", "Яркость Y (%)", "Координата x", "Координата y"
            )
            val rows = records.map {
                listOf<Any>(
                    it.id, it.timestamp, it.sampleName, it.format,
                    it.cieWhiteness, it.yLuminance, it.xCoord, it.yCoord
                )
            }

            val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(exportDir, "Whiteness_Report_$timeStamp.xlsx")

            FileOutputStream(file).use { stream ->
                XlsxWriter.write(
                    out = stream,
                    sheetName = "Белизна текстиля",
                    header = header,
                    rows = rows,
                    columnWidths = listOf(6.0, 20.0, 18.0, 9.0, 16.0, 14.0, 14.0, 14.0)
                )
            }
            shareExcelFile(context, file)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(context, "Ошибка экспорта: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareExcelFile(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Сохранить или отправить отчет Excel"))
    }
}
