# Welington IPTV Player

Player IPTV nativo para **Android TV Box e Celular Android** (**Xtream Codes + M3U/M3U8**) ultra-fluido em **Kotlin + LibVLC 3.6.5 + SQLite**, projetado para rodar liso em **Android TV Box** de pouca memória RAM e se adaptar automaticamente ao **Modo Mobile** em celulares Android.

## Principais Recursos (v5.8.0)

### Interface, Navegação & Desempenho
- **Visual TV por Assinatura (SKY / Claro TV+):** tela cheia instantânea (0 ms, sem tela preta) com **faixa inferior translúcida estilo SKY** (número do canal, logo, programa atual, barra de progresso, *A seguir* e relógio), **Mini-Guia lateral transparente** sobre o vídeo (tecla **◀** com troca rápida de categorias) e aba **GUIA TV** com grade de programação horizontal, linha de status *AGORA* e barra de atalhos do controle no rodapé.
- **Prateleira Continuar Assistindo & Próximo Episódio entre Temporadas:** faixa horizontal dedicada no topo de **Filmes** e **Séries**, salvamento periódico a cada 15s, remoção automática de filmes concluídos, retenção inteligente de séries enquanto houver próximos episódios, transição contínua inclusive de final de temporada para o `S+1 E01` e opção para ligar/desligar o próximo episódio automático.
- **Integração com a Tela Inicial do Android TV (API 26+):** publica automaticamente títulos em andamento na faixa nativa **Continuar Assistindo (Watch Next)** e mantém o canal de prévia **"Favoritos & Continuar"** com *deep-links* `streamxlite://play` (ativável em **⚙ Config → TV Box & Automação**).
- **Layout 3 Zonas na TV Box & Modo Mobile com Barra Inferior:** categorias, guia de canais com EPG ao vivo e pré-visualização na TV Box; detecção automática de celular com orientação livre, barra inferior (**Ao Vivo**, **Filmes**, **Séries**, **Favoritos**, **Continuar**) e grade adaptativa.
- **Scroll Fluido 60fps & Arquitetura Modular:** `MainActivity` refatorada em `MainCatalogViewModel`, `LivePreviewController` e `MainDialogsController`; SQLite WAL atômico com banco isolado por perfil, busca global sem acentos (`search_name`), páginas de 100 itens, fallback de capas/logos (**iTunes → Wikipedia → TVMaze** + `tv-logos`) e 4 temas visuais (**Azul Sky**, **AMOLED**, **Cinema Vermelho**, **Cinema Dark**) com ajuste de fonte.

### Player 100% LibVLC, Catch-up, Idiomas & Reconexão Inteligente
- **Motor Nativo LibVLC 3.6.5:** decodificação universal (AC-3, E-AC-3, DTS, TrueHD, Opus, FLAC, H.264/HEVC) para `.ts`, `.m3u8`, VOD, séries e replay, sem ExoPlayer/Media3.
- **Reconexão Automática com Backoff & Watchdog de Congelamento:** reconexão exponencial automática (até 8 tentativas em TV Ao Vivo / 5 em VOD) alternando protocolo **TS ↔ HLS**, detecção de congelamento silencioso após 14s sem avanço de frame (tanto no player quanto na prévia em tela cheia) e reconexão manual sob demanda.
- **Catch-up / Timeshift (`↺`):** detecta automaticamente canais com arquivo Xtream (`tv_archive`) ou M3U (`catchup`), exibe o selo `↺` na lista e no guia, busca a grade com passado (`get_simple_data_table`) e permite assistir programas anteriores em modo **⏪ REPLAY** com fallback automático entre `/timeshift/...` e `timeshift.php`.
- **Idioma Preferido de Áudio e Legendas:** configure em **⚙ Config** o idioma padrão de áudio (**Português**, **Inglês**, **Espanhol** ou **Original**) e legendas (**Auto (PT se áudio estrangeiro)**, **Português**, **Inglês**, **Espanhol** ou **Desligada**), respeitando qualquer troca manual feita no menu do vídeo.
- **Nivelador de Volume, Legendas Externas & Controles:** `compressor:normvol` (**Forte**, **Suave**, **Noturno / Voz**, **Desligado**), saída VOD (**Auto**, **Stereo PCM**, **Passthrough HDMI**), atraso de áudio/legendas (`±0,5s`), OpenSubtitles e `.srt`/`.ass`/`.vtt`, **Pular Abertura**, velocidade (`0.75x–2.0x`), bloqueio de tela (`🔒`), PiP, gestos mobile e zapping (`CH+`/`CH-`, dígitos `0–9`, tecla `0` Recall).

### Perfis Isolados, Lembretes EPG, Diagnóstico & Atualização Segura
- **Multi-Perfis / Multi-Listas Isolados (+ Modo Kids):** crie perfis independentes (**Xtream**, **M3U** ou **Perfil Familiar**) onde cada perfil tem seu próprio banco SQLite, favoritos, histórico, recents, categorias fixadas/ocultas, afiliadas e PIN. O **Modo Kids** ativa automaticamente o bloqueio de conteúdo adulto (`+18`) com PIN inicial `0000`.
- **Lembretes Persistentes de EPG (`🔔`):** salvos no SQLite e agendados via `AlarmManager` + `BroadcastReceiver` (restaurados após reinício da TV Box), com opção em cada agendamento entre **Notificar / perguntar** ou **Trocar canal automaticamente** na hora do programa, além de tela para listar e cancelar lembretes futuros.
- **Sincronização de EPG em Segundo Plano (`WorkManager`):** tarefa periódica a cada 12h restrita a redes **Wi-Fi / Ethernet** (`UNMETERED`) e bateria não crítica, mantendo o guia atualizado antes mesmo de abrir o app (ativável em **⚙ Config**).
- **Logs Locais de Falhas (Zero Telemetria):** grava relatórios de exceções não tratadas localmente (até 10 arquivos / 32 KB cada) com remoção automática de senhas e credenciais de URLs; visualização, compartilhamento no celular e download na TV Box via QR Code (`/logs?t=...`).
- **Segurança & Pareamento QR:** credenciais criptografadas com **AndroidKeyStore AES-256-GCM** (API 23+), PIN em **SHA-256 com salt**, URLs escapadas, `allowBackup="false"` e transferência de credenciais/favoritos/histórico via QR Code autenticado por token.
- **OTA por ABI, Rollout Gradual & Atualização Obrigatória:** `version.json` multi-ABI (`arm64-v8a`, `armeabi-v7a` e `universal`) com verificação SHA-256, suporte a liberação gradual por percentual (`rolloutPercent` determinístico por dispositivo) e versão mínima obrigatória (`minRequiredVersionCode`).

## Arquitetura & Otimização do APK
- **Linguagem:** Kotlin + ViewBinding + Coroutines + `ViewModel` (`compileSdk = 35`, `targetSdk = 34`, `minSdk = 21`)
- **Mídia & Background:** `org.videolan.android:libvlc-all:3.6.5`, `androidx.work:work-runtime-ktx:2.9.1` e `androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6`
- **Banco, Rede & Imagens:** `SQLiteOpenHelper` v7 (WAL + staging atômico + DB por perfil), OkHttp `4.12.0`, Gson `2.11.0`, Coil `2.7.0` e ZXing `4.3.0`
- **APKs Separados por ABI:** `splits.abi` gera APKs enxutos específicos para `arm64-v8a` e `armeabi-v7a` (~45% menores por remover bibliotecas nativas LibVLC de outra arquitetura), além do APK universal de compatibilidade, todos com R8/ProGuard e `shrinkResources`.
- **Qualidade & Testes:** análise estática com **Detekt** (`config/detekt/detekt.yml`), atualização automática de dependências via **Dependabot** (`.github/dependabot.yml`) e testes unitários JVM (`gradle testDebugUnitTest --no-daemon`) cobrindo URLs/timeshift, normalização/busca, XMLTV, M3U, PIN, OTA (ABI/rollout/obrigatória), política de reconexão, seleção de faixas de idioma e mascaramento de crash logs.

## Build & Release (GitHub Actions)
Cada *pull request* executa **Detekt**, testes unitários e validação do build de release; cada push na `main` (ou `workflow_dispatch` com parâmetros opcionais de `rollout_percent` e `min_required_version_code`) compila e assina os 3 APKs (`arm64-v8a`, `armeabi-v7a` e `universal`), gera o `version.json` multi-ABI com SHA-256 de cada arquivo e publica tudo na *Release* do repositório.

> **Dica de segurança (Keystore via GitHub Secrets):** o workflow aceita opcionalmente os secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD`. Quando configurados, eles substituem automaticamente o arquivo local `app/streamx.keystore`.

