package com.example.handcursor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        fun button(t: String, f: () -> Unit) = box.addView(Button(this).apply { text = t; setOnClickListener { f() } })
        fun label(t: String) = box.addView(TextView(this).apply { text = t; setPadding(0, 32, 0, 8) })
        fun slider(t: String, key: String, def: Int) {
            label(t)
            box.addView(SeekBar(this).apply {
                max = 100
                progress = p.getInt(key, def)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { p.edit().putInt(key, v).apply() }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            })
        }
        button("1. อนุญาตกล้อง") { requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) }
        button("2. เปิด/ปิด Hand Cursor") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        box.addView(Switch(this).apply {
            text = "โหมด Debug"
            isChecked = p.getBoolean("debug", true)
            setOnCheckedChangeListener { _, on -> p.edit().putBoolean("debug", on).apply() }
        })
        label("ตำแหน่งหน้าต่าง Debug")
        box.addView(Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                listOf("บนขวา", "บนซ้าย", "ล่างขวา", "ล่างซ้าย"))
            setSelection(p.getInt("corner", 0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: AdapterView<*>?, v: View?, i: Int, id: Long) { p.edit().putInt("corner", i).apply() }
                override fun onNothingSelected(a: AdapterView<*>?) {}
            }
        })
        fun choice(t: String, key: String, def: Int) {
            label(t)
            box.addView(Spinner(this).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                    listOf("หน้าโฮม", "ย้อนกลับ", "แอปล่าสุด", "ไม่ทำอะไร"))
                setSelection(p.getInt(key, def))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(a: AdapterView<*>?, v: View?, i: Int, id: Long) { p.edit().putInt(key, i).apply() }
                    override fun onNothingSelected(a: AdapterView<*>?) {}
                }
            })
        }
        choice("กำมือ ✊", "fist", 0)
        choice("ชูสองนิ้ว ✌️", "peace", 1)
        slider("ขนาดหน้าต่าง Debug", "size", 40)
        slider("ความไวการจีบ (ขวา = จีบติดง่ายขึ้น)", "pinch", 40)
        slider("ความนิ่งของเคอร์เซอร์ (ขวา = นิ่งขึ้น แต่หน่วงขึ้น)", "smooth", 50)
        setContentView(ScrollView(this).apply { addView(box) })
    }
}
