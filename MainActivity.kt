package com.example.handcursor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 200, 48, 48) }
        box.addView(Button(this).apply {
            text = "1. อนุญาตกล้อง"
            setOnClickListener { requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) }
        })
        box.addView(Button(this).apply {
            text = "2. เปิด/ปิด Hand Cursor ในการช่วยเหลือพิเศษ"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        setContentView(box)
    }
}
