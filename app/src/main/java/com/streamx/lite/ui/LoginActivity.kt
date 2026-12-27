package com.streamx.lite.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.streamx.lite.BuildConfig
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityLoginBinding
import com.streamx.lite.model.Credentials
import com.streamx.lite.net.QrPairingServer
import com.streamx.lite.updater.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var prefs: PrefsManager
    private var pairingServer: QrPairingServer? = null
    private var pairingDialog: AlertDialog? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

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
        binding.root.setBackgroundColor(ThemeUtils.bgColor(this))

        binding.btnConnect.setOnClickListener {
            val server = binding.etServer.text.toString().trim()
            val user = binding.etUsername.text.toString().trim()
            val pass = binding.etPassword.text.toString().trim()

            // Auto-detect M3U if user pasted an M3U URL with empty user/pass
            if (server.isNotEmpty() && user.isEmpty() && pass.isEmpty() &&
                (server.contains(".m3u", ignoreCase = true) || server.contains("type=m3u", ignoreCase = true))
            ) {
                val url = if (server.startsWith("http://") || server.startsWith("https://")) server else "http://$server"
                authenticate(Credentials.forM3u(url))
                return@setOnClickListener
            }

            if (server.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                binding.tvStatus.text = "Preencha servidor, usuário e senha (ou use Lista M3U)."
                return@setOnClickListener
            }

            val normalizedServer = if (server.startsWith("http://") || server.startsWith("https://")) {
                server
            } else {
                "http://$server"
            }

            authenticate(Credentials(normalizedServer, user, pass))
        }

        binding.btnM3uLogin.setOnClickListener {
            showM3uLoginDialog()
        }

        binding.btnQrLogin.setOnClickListener {
            showQrPairingDialog()
        }

        val updater = AppUpdater(this, (application as StreamXApp).okHttpClient)
        binding.btnCheckUpdate.text = "Verificar atualizações (v${BuildConfig.VERSION_NAME})"
        binding.btnCheckUpdate.setOnClickListener {
            Toast.makeText(this, "Verificando atualizações...", Toast.LENGTH_SHORT).show()
            updater.checkForUpdate(lifecycleScope, BuildConfig.GITHUB_REPO, silentIfUpToDate = false)
        }
        updater.checkForUpdate(lifecycleScope, BuildConfig.GITHUB_REPO, silentIfUpToDate = true)
    }

    private fun showM3uLoginDialog() {
        val input = EditText(this).apply {
            hint = "http://servidor.com/lista.m3u"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Entrar com Lista M3U / M3U8")
            .setMessage("Cole a URL completa da sua lista M3U:")
            .setView(input)
            .setPositiveButton("Conectar") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isBlank()) {
                    Toast.makeText(this, "Informe a URL da lista M3U.", Toast.LENGTH_SHORT).show()
                } else {
                    val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
                    authenticate(Credentials.forM3u(url))
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showQrPairingDialog() {
        stopPairingServer()

        val server = QrPairingServer { payload ->
            pairingDialog?.dismiss()
            stopPairingServer()

            lifecycleScope.launch {
                val syncedCount = payload.syncData?.let { data ->
                    withContext(Dispatchers.IO) { IptvDatabase(this@LoginActivity).importUserStateJson(data) }
                } ?: 0

                val creds = payload.credentials
                if (creds != null) {
                    binding.etServer.setText(creds.serverUrl)
                    if (!creds.isM3u) {
                        binding.etUsername.setText(creds.username)
                        binding.etPassword.setText(creds.password)
                    }
                    val extra = if (syncedCount > 0) " (+$syncedCount itens sincronizados)" else ""
                    val kind = if (creds.isM3u) "Lista M3U recebida" else "Dados recebidos"
                    binding.tvStatus.text = "$kind do celular$extra! Conectando..."
                    Toast.makeText(this@LoginActivity, "$kind do celular$extra!", Toast.LENGTH_SHORT).show()
                    authenticate(creds)
                } else if (syncedCount > 0) {
                    Toast.makeText(this@LoginActivity, "$syncedCount favoritos/itens importados!", Toast.LENGTH_LONG).show()
                }
            }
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
                "2. No celular, abra Configurações → Enviar para TV (QR Code)\n" +
                "3. Escolha enviar Xtream, Lista M3U ou Favoritos e aponte para este código\n\n" +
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
        binding.btnM3uLogin.isEnabled = false
        binding.btnQrLogin.isEnabled = false
        binding.progressLogin.visibility = View.VISIBLE
        binding.tvStatus.text = if (creds.isM3u) "Validando Lista M3U..." else "Validando conta Xtream Codes..."

        lifecycleScope.launch {
            val result = repo.authenticate(creds)
            binding.progressLogin.visibility = View.GONE
            binding.btnConnect.isEnabled = true
            binding.btnM3uLogin.isEnabled = true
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
