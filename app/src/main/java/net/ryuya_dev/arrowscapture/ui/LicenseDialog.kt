package net.ryuya_dev.arrowscapture.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import net.ryuya_dev.arrowscapture.R

/** 一覧の上に本文を開き、戻る操作で元のスクロール位置に戻れるようにする。 */
class LicenseDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val builder = MaterialAlertDialogBuilder(requireContext())
        val module = arguments?.getString("module")
        val entry = LicenseCatalog.entries.find { it.module == module }
        if (entry == null) {
            return builder
                .setTitle(R.string.open_source_licenses)
                .setView(licenseList(builder.context))
                .setPositiveButton(R.string.license_close, null)
                .create()
        }

        val body = try {
            resources.assets.open(entry.asset).bufferedReader().use { it.readText() }
        } catch (_: IOException) {
            getString(R.string.license_read_error)
        }
        return builder
            .setTitle(entry.name)
            .setMessage(getString(R.string.license_document, entry.coordinate, entry.license, body))
            .setPositiveButton(R.string.license_back, null)
            .create()
    }

    private fun licenseList(context: Context): ListView {
        val entries = LicenseCatalog.entries
        val titles = entries.map { entry ->
            val name = getString(entry.name)
            if (entry.version == null) name else getString(R.string.license_version, name, entry.version)
        }
        return ListView(context).apply {
            id = android.R.id.list
            divider = null
            adapter = object : ArrayAdapter<String>(context, R.layout.license_item, android.R.id.text1, titles) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = super.getView(position, convertView, parent)
                    row.findViewById<TextView>(android.R.id.text2).text = entries[position].license
                    return row
                }
            }
            setOnItemClickListener { _, _, position, _ ->
                LicenseDialog().apply {
                    arguments = Bundle().apply { putString("module", entries[position].module) }
                }.show(childFragmentManager, "license_text")
            }
        }
    }
}
