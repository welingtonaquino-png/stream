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
import android.net.Uri
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.streamx.lite.net.QrPairingServer
import okhttp3.Request
import org.json.JSONObject
import com.streamx.lite.updater.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var prefs: PrefsManager
    private var pairingServer: QrPairingServer? = null
    private var pairingDialog: AlertDialog? = null

    private val pullFromTvScanner = registerForActivityResult(ScanContract()) { result ->
        val scanned = result.contents?.trim().orEmpty()
        if (scanned.isNotBlank()) {
            pullAccountFromTv(scanned)
        }
    }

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
            if (!DeviceUtils.hasCamera(this)) {
                showQrPairingDialog()
                return@setOnClickListener
            }
            val options = arrayOf(
                "📥 Puxar conta da TV Box (Ler QR Code da TV)",
                "📺 Mostrar QR Code nesta tela (Receber do Celular)"
            )
            AlertDialog.Builder(this)
                .setTitle("Conectar por QR Code")
                .setItems(options) { _, which ->
                    if (which == 0) {
                        val opts = ScanOptions().apply {
                            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            setPrompt("Aponte a câmera para o QR Code na tela da TV Box")
                            setBeepEnabled(true)
                            setOrientationLocked(false)
                        }
                        pullFromTvScanner.launch(opts)
                    } else {
                        showQrPairingDialog()
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        val updater = AppUpdater(this, (application as StreamXApp).okHttpClient)
        binding.btnCheckUpdate.text = "Verificar atualizações (v${BuildConfig.VERSION_NAME})"
        binding.btnCheckUpdate.setOnClickListener {
            Toast.makeText(this, "Verificando atualizações...", Toast.LENGTH_SHORT).show()
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
        }
        if (!StartupGateActivity.checkedThisSession) {
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = true)
        }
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

    private fun pullAccountFromTv(scannedUrl: String) {
        val endpoint = QrTransferHelper.parseQrEndpoint(scannedUrl)
        if (endpoint == null) {
            Toast.makeText(this, "QR Code inválido. Gere o QR Code nas Configurações da TV Box.", Toast.LENGTH_LONG).show()
            return
        }
        binding.tvStatus.text = "Conectando à TV Box para puxar a conta..."
        val app = application as StreamXApp
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val res = QrTransferHelper.pullFromTvSync(app.okHttpClient, app.database, endpoint)
                withContext(Dispatchers.Main) {
                    val newCreds = res.credentials
                    if (newCreds != null) {
                        binding.etServer.setText(newCreds.serverUrl)
                        if (!newCreds.isM3u) {
                            binding.etUsername.setText(newCreds.username)
                            binding.etPassword.setText(newCreds.password)
                        }
                        val extra = if (res.syncedCount > 0) " (+${res.syncedCount} itens)" else ""
                        binding.tvStatus.text = "Conta recebida da TV Box$extra! Conectando..."
                        authenticate(newCreds)
                    } else {
                        binding.tvStatus.text = "Nenhuma conta encontrada na TV Box."
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Erro ao puxar da TV: ${e.message}"
                    Toast.makeText(this@LoginActivity, "Erro: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showQrPairingDialog() {
        stopPairingServer()
        val app = application as StreamXApp

        val server = QrPairingServer { payload ->
            pairingDialog?.dismiss()
            stopPairingServer()

            lifecycleScope.launch {
                val syncedCount = payload.syncData?.let { data ->
                    withContext(Dispatchers.IO) { app.database.importUserStateJson(data) }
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

        val helpText = "1. Conecte o celular no mesmo Wi-Fi da TV\n" +
            "2. No celular, abra Configurações → Enviar para TV (QR Code)\n" +
            "3. Escolha enviar Xtream, Lista M3U ou Favoritos e aponte para este código\n\n" +
            "Rede local: http://${server.localIp}:${server.port}"

        pairingDialog = AlertDialog.Builder(this)
            .setTitle("Conectar pelo Celular (QR Code)")
            .setView(QrTransferHelper.buildQrDialogView(this, qrBitmap, helpText))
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
        val repo = XtreamRepository(app.okHttpClient, app.database)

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
        val next = Intent(this, MainActivity::class.java).apply {
            intent?.data?.let { data = it }
        }
        startActivity(next)
        finish()
    }
}
