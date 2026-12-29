# Welington IPTV Player

Player IPTV nativo para **Android TV Box e Celular Android** (**Xtream Codes + M3U/M3U8**) ultra-fluido em **Kotlin + LibVLC 3.6.5 + SQLite**, projetado para rodar liso em **Android TV Box** de pouca memória RAM e se adaptar automaticamente ao **Modo Mobile** em celulares Android.

## Principais Recursos (v5.7.0)

### Interface, Navegação & Desempenho
- **Visual TV por Assinatura (SKY / Claro TV+):** tela cheia instantânea (0 ms, sem tela preta) com **faixa inferior translúcida estilo SKY** (número do canal, logo, programa atual, barra de progresso, *A seguir* e relógio), **Mini-Guia lateral transparente** sobre o vídeo (tecla **◀** com troca rápida de categorias) e aba **GUIA TV** com grade de programação horizontal, linha de status *AGORA* e barra de atalhos do controle no rodapé.
- **Layout 3 Zonas na TV Box:** categorias à esquerda, guia de canais com EPG ao vivo no centro e painel de pré-visualização com Mini-Player à direita.
- **Modo Mobile com Barra Inferior:** detecta celulares automaticamente, libera orientação retrato/paisagem, exibe barra de navegação inferior para o polegar (**Ao Vivo**, **Filmes**, **Séries**, **Favoritos**, **Continuar**), seletor compacto de categorias e grade adaptativa.
- **Scroll Fluido 60fps & SQLite WAL Atômico:** modo *Write-Ahead Logging* (WAL), instância única compartilhada do banco, sincronização atômica via tabelas de *staging* (nunca apaga o catálogo local se a rede cair), selos em cache limitado (`LruCache`), busca de EPG/logos/preview com debounce inteligente, busca global sem acentos (`search_name`), páginas de 100 itens com proteção contra condições de corrida e foco D-Pad travado.
- **Cards de Capas, Tela de Detalhes & Hero Card de Séries:** pôsteres arredondados com gradiente inferior, animação suave de zoom no foco D-Pad, barra de progresso visual em filmes/séries iniciados, tela dedicada de detalhes de filme com títulos relacionados e cabeçalho Hero Card com capa, sinopse e temporadas/episódios na tela de séries.
- **Fallback Inteligente de Capas e Logos:** limpeza automática de prefixos IPTV (`BR |`, `4K`, `FHD`, `DUB/LEG`, etc.), busca em cascata gratuita (**iTunes BR/US → Wikipedia PT/EN → TVMaze** para filmes e séries; catálogo com +115 canais + detecção automática no `tv-logos` para TV ao vivo) e selos monograma coloridos com iniciais quando não houver imagem disponível.
- **Tela de Configurações em 5 Seções:** painel dedicado em tela cheia (barra lateral na TV Box / abas no topo no celular) com cartões visuais, descrições e atualização instantânea para **Player & Áudio**, **Aparência**, **TV Box & Automação**, **Conta & Sync** e **Segurança & Sistema** (incluindo limpeza de cache de capas/logos e legendas).
- **4 Temas Visuais & Tamanho da Fonte:** escolha entre **Azul Sky**, **AMOLED Preto Puro**, **Cinema Vermelho** e **Cinema Dark** (com cores de destaque dinâmicas) e ajuste o tamanho da fonte (`Normal`, `+15%`, `+30%`) em **⚙ Config**.
- **Organização & Busca Global (`Tudo`):** segure **OK** em categorias para **Fixar no topo (📌)** ou **Ocultar**, busque simultaneamente em TV, Filmes e Séries no SQLite sem depender de acentuação, filtre canais por qualidade (**4K / Full HD / HD / SD / Melhor 1x**), alterne ordenação **Padrão / A–Z** e acesse o histórico dos últimos 10 canais.

### Player 100% LibVLC, Áudio & Vídeo
- **Motor Nativo LibVLC 3.6.5:** decodificação universal de vídeo e áudio (AC-3, E-AC-3, DTS, TrueHD, Opus, FLAC, MP2, H.264/HEVC) com suporte a fluxos `.ts`, `.m3u8`, VOD e séries, sem depender de ExoPlayer/Media3.
- **Nivelador de Volume & Modo Noturno (Voz):** proteção contra comerciais e canais com som estourado diretamente no pipeline de áudio do LibVLC (`compressor:normvol`), ajustável em **⚙ Config** e no menu de áudio do player (**Forte**, **Suave**, **Noturno / Voz** e **Desligado**), além de seleção de saída de áudio VOD (**Auto**, **Stereo PCM**, **Passthrough HDMI**).
- **Gaveta Lateral de Canais & Episódios + Menu `⚙ Mais`:** troca rápida de canal ou episódio sem sair da reprodução, com respeito ao filtro de qualidade, afiliadas preferidas e controle parental, além de atalhos de **Protocolo TS/HLS**, **Canal Anterior**, **Recentes**, **Formato de Tela**, **Info Técnica** e **Player Externo**.
- **Bloqueio de Tela (`🔒`):** trava toques acidentais durante a reprodução no celular ou tablet com botão flutuante de desbloqueio.
- **Sincronização de Áudio/Legendas e Legendas Externas:** ajuste fino de atraso (`±0,5s`) em áudio e legendas, busca online de legendas (OpenSubtitles) e carregamento de arquivos `.srt`, `.ass` e `.vtt` locais ou por URL com limpeza automática do cache.
- **Pular Abertura, Velocidade & Próximo Episódio Automático:** botão inteligente **Pular Abertura**, controle de velocidade (`0.75x` a `2.0x`) em Filmes/Séries e cartão de contagem regressiva de 10s para iniciar o próximo episódio automaticamente.
- **Zapping, Reconexão & Gestos:** `CH+`/`CH-`, dígitos `0–9`, tecla `0` para **Canal Anterior (Recall)**, teclas `Play`/`Pause` dedicadas de controles remotos, reconexão progressiva automática em 4 tentativas, gestos de brilho/volume/avanço ±10s no celular e **Picture-in-Picture (PiP)** com liberação segura de recursos.

### Segurança, Login, Pareamento Wi-Fi & Automação
- **Proteção de Credenciais & PIN:** senhas criptografadas com **AndroidKeyStore AES-256-GCM** (API 23+), PIN de Controle Parental armazenado como hash **SHA-256 com salt**, URLs Xtream devidamente escapadas (suporte a senhas com `&`, `#`, `@`, `+`, `/`) e `android:allowBackup="false"`.
- **Suporte Xtream Codes e M3U/M3U8:** entre com servidor/usuário/senha ou diretamente via link de playlist M3U.
- **Pareamento Local via QR Code (TV ↔ Celular):** escaneie o QR Code na tela da TV Box pelo celular na mesma rede Wi-Fi para enviar ou puxar credenciais Xtream / lista M3U — incluindo **favoritos, categorias fixadas/ocultas e histórico de reprodução** — com validação obrigatória de token em todas as rotas do servidor local.
- **Atualização OTA Integrada com Verificação SHA-256:** verifica, valida o hash SHA-256 e instala novas versões diretamente das *Releases* do GitHub (inclusive orientando a permissão de fontes desconhecidas no Android 8+), preservando login, favoritos e histórico.
- **Catálogo & Rotina:** Continuar Assistindo com episódios vistos (`✓`), lembretes deduplicados no Guia EPG 24h (`🔔`), inicialização automática ao ligar a TV Box (`BootReceiver`), Sleep Timer, aviso de vencimento da conta, multi-servidores (Perfis), sincronização silenciosa 24h e Controle Parental por PIN.

## Arquitetura & Otimização do APK
- **Linguagem:** Kotlin + ViewBinding + Coroutines (`compileSdk = 35`, `targetSdk = 34`, `minSdk = 21`)
- **Mídia:** `org.videolan.android:libvlc-all:3.6.5`
- **QR Code / Pareamento Local:** ZXing Android Embedded `4.3.0` + `core:3.3.3` + servidor HTTP local com pool de threads limitado
- **Banco e Imagens:** `SQLiteOpenHelper` (WAL + staging atômico), OkHttp `4.12.0`, Gson `2.11.0` e Coil `2.7.0`
- **Testes Unitários (JVM):** JUnit 4 (`gradle testDebugUnitTest --no-daemon`) cobrindo URLs/encoding, normalização e busca, parser XMLTV, parser M3U, hash de PIN e comparador de versões OTA.
- **APK otimizado:** compilado para arquiteturas ARM (`armeabi-v7a` e `arm64-v8a`), ícones/banner em WebP e R8/ProGuard com `shrinkResources`.

## Build & Release (GitHub Actions)
Cada *pull request* executa os testes unitários e valida o build de release; cada push na branch `main` (ou tag `v*`) roda os testes, compila o APK assinado, calcula o hash SHA-256 em `version.json` e publica o `StreamX-Lite-TV.apk` nas *Releases* do repositório para atualização direta no app.

> **Dica de segurança (Keystore via GitHub Secrets):** o workflow aceita opcionalmente os secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD`. Quando configurados, eles substituem automaticamente o arquivo local `app/streamx.keystore`.
