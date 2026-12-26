package com.streamx.lite.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityLoginBinding
import com.streamx.lite.model.Credentials
import kotlinx.coroutines.launch

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var prefs: PrefsManager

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
    }

    private fun authenticate(creds: Credentials) {
        val app = application as StreamXApp
        val repo = XtreamRepository(app.okHttpClient, IptvDatabase(this))

        binding.btnConnect.isEnabled = false
        binding.progressLogin.visibility = View.VISIBLE
        binding.tvStatus.text = "Validando conta Xtream Codes..."

        lifecycleScope.launch {
            val result = repo.authenticate(creds)
            binding.progressLogin.visibility = View.GONE
            binding.btnConnect.isEnabled = true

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
