package com.streamx.lite.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityLoginBinding
import com.streamx.lite.model.Credentials
import com.streamx.lite.net.QrPairingServer
import kotlinx.coroutines.launch

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var prefs: PrefsManager
    private var pairingServer: QrPairingServer? = null
    private var pairingDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceUtils.applyOrientationForDevice(this)
        prefs = PrefsManager(this)

        if (prefs.getCredentials() != null) {
            openMain()
            return
        }

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnConnect.setOnClickListener {
            val server = binding.etServer.text.toString().trim()
            val user = binding.etUsername.text.toString().trim()
            val pass = binding.etPassword.text.toString().trim()

            if (server.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                binding.tvStatus.text = "Preencha servidor, usuário e senha."
                return@setOnClickListener
            }

            val normalizedServer = if (server.startsWith("http://") || server.startsWith("https://")) {
                server
            } else {
                "http://$server"
            }

            authenticate(Credentials(normalizedServer, user, pass))
        }

        binding.btnQrLogin.setOnClickListener {
            showQrPairingDialog()
        }
    }

    private fun showQrPairingDialog() {
        stopPairingServer()

        val server = QrPairingServer { creds ->
            pairingDialog?.dismiss()
            stopPairingServer()
            binding.etServer.setText(creds.serverUrl)
            binding.etUsername.setText(creds.username)
            binding.etPassword.setText(creds.password)
            binding.tvStatus.text = "Dados recebidos do celular! Conectando..."
            Toast.makeText(this, "Dados recebidos do celular!", Toast.LENGTH_SHORT).show()
            authenticate(creds)
        }

        val pairUrl = server.start()
        if (pairUrl == null) {
            Toast.makeText(
                this,
                "Conecte a TV Box ao Wi-Fi ou cabo de rede para gerar o QR Code.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        pairingServer = server

        val qrBitmap = try {
            QrPairingServer.generateQrBitmap(pairUrl, 440)
        } catch (e: Exception) {
            stopPairingServer()
            Toast.makeText(this, "Erro ao gerar QR Code: ${e.message}", Toast.LENGTH_SHORT).show()
            return
        }

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val qrSize = (220 * dp).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }

        val ivQr = ImageView(this).apply {
            setImageBitmap(qrBitmap)
            setBackgroundColor(Color.WHITE)
            val qrPad = (8 * dp).toInt()
            setPadding(qrPad, qrPad, qrPad, qrPad)
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
        }

        val tvHelp = TextView(this).apply {
            text = "1. Conecte o celular no mesmo Wi-Fi da TV\n" +
                "2. No app do celular, abra Configurações → Enviar login para TV (QR Code)\n" +
                "3. Aponte a câmera para este código\n\n" +
                "Rede local: http://${server.localIp}:${server.port}"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, (14 * dp).toInt(), 0, 0)
        }

        container.addView(ivQr)
        container.addView(tvHelp)

        pairingDialog = AlertDialog.Builder(this)
            .setTitle("Conectar pelo Celular (QR Code)")
            .setView(container)
            .setNegativeButton("Cancelar") { _, _ -> stopPairingServer() }
            .setOnDismissListener { stopPairingServer() }
            .show()
    }

    private fun stopPairingServer() {
        pairingServer?.stop()
        pairingServer = null
    }

    override fun onDestroy() {
        pairingDialog?.dismiss()
        stopPairingServer()
        super.onDestroy()
    }

    private fun authenticate(creds: Credentials) {
        val app = application as StreamXApp
        val repo = XtreamRepository(app.okHttpClient, IptvDatabase(this))

        binding.btnConnect.isEnabled = false
        binding.btnQrLogin.isEnabled = false
        binding.progressLogin.visibility = View.VISIBLE
        binding.tvStatus.text = "Validando conta Xtream Codes..."

        lifecycleScope.launch {
            val result = repo.authenticate(creds)
            binding.progressLogin.visibility = View.GONE
            binding.btnConnect.isEnabled = true
            binding.btnQrLogin.isEnabled = true

            result.onSuccess { status ->
                prefs.saveCredentials(creds)
                binding.tvStatus.text = "Conectado ($status)!"
                openMain()
            }.onFailure { err ->
                binding.tvStatus.text = "Falha: ${err.message}"
            }
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
