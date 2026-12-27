# Welington IPTV Player

Player IPTV nativo (Xtream Codes) ultra-fluido em **Kotlin + Media3 (ExoPlayer) + FFmpeg + SQLite**, projetado para rodar liso em **Android TV Box** de pouca memória RAM e se adaptar automaticamente ao **Modo Mobile** em celulares Android.

## Principais Recursos (v3.3)

### Interface & Navegação
- **Layout 3 Zonas na TV Box:** categorias à esquerda, guia de canais com EPG ao vivo no centro e painel de pré-visualização com Mini-Player à direita (transição instantânea sem recarregar para Tela Cheia).
- **Modo Mobile automático:** detecta celulares automaticamente, libera orientação retrato/paisagem, usa cabeçalho rolável, seletor compacto de categorias, grade adaptativa (2 colunas em retrato / 3 em paisagem) e abertura de canais ao vivo em 1 toque.
- **Organização de categorias:** segure **OK** (ou toque longo) em qualquer categoria para **Fixar no topo (📌)** ou **Ocultar** (reexibível em **⚙ Config**).
- **Busca Global Unificada (`Tudo`):** pesquise simultaneamente em TV Ao Vivo, Filmes e Séries de uma única vez no SQLite.
- **Histórico dos últimos 10 canais:** botão **Recentes** na tela inicial (e toque longo em **Anterior** no player) para alternar rápido entre os canais mais assistidos.
- **Ordenação em Filmes e Séries:** alternância rápida entre ordem padrão do servidor (mais recentes) e ordem alfabética (**A–Z**).
- **Fallback automático de logos e capas:** quando o servidor não envia imagem ou o link está quebrado, busca automaticamente logos de canais brasileiros (`tv-logos`), capas de séries (**TVMaze**) e filmes (**iTunes BR**), salvando no SQLite local para carregamento instantâneo.

### Player, Áudio & Vídeo
- **Áudio universal sem silêncio:** decodificador **FFmpeg** integrado (`media3-ffmpeg-decoder`) para AC-3, E-AC-3, DTS, TrueHD, Opus, FLAC e MP2, com downmix explícito de 3/4/5/5.1/6.1/7.1 canais para **2.0 estéreo PCM** (evita mudo em TVs HDMI) e preferência automática por faixa em português.
- **Zapping rápido na TV Box:** `CH+`/`CH-` (ou Cima/Baixo) trocam de canal instantaneamente, dígitos `0–9` pulam direto para o número do canal, **Esquerda** abre a gaveta rápida com EPG e **Direita** alterna para o canal anterior (*Recall*).
- **Gestos e PiP no celular:** deslizar na esquerda ajusta o **brilho**, na direita ajusta o **volume**, toque duplo nas laterais avança/volta **10 segundos**, e ao minimizar o vídeo entra em **Picture-in-Picture (PiP)**.
- **Perfil de Buffer ajustável (`Rápido / Normal / Estável`):** escolha entre zapping de 800 ms ou buffer reforçado (2 s / 5 s) para redes oscilantes.
- **Relógio discreto fixo no player:** opção em **⚙ Config** para manter a hora visível no canto da tela cheia.
- **Selo técnico discreto:** exibe no topo do player a resolução, FPS, codec/canais de áudio e minutos restantes do Sleep Timer.
- **Legendas personalizáveis:** escolha tamanho (`Pequena`, `Média`, `Grande`) e cor (`Branca` ou `Amarela` com contorno preto) em **⚙ Config**.
- **Troca TS/HLS, Reconexão e Player Externo:** reconexão automática até 3x, alternância rápida entre `.ts` e `.m3u8`, limite opcional de resolução (`Auto / 1080p / 720p`) e botão para abrir em player externo.

### Catálogo, Histórico & Automação
- **Continuar Assistindo & Episódios Vistos (`✓`):** salva no SQLite o minuto exato de filmes e séries, marca episódios concluídos com `✓` e foca automaticamente no próximo episódio não assistido.
- **Lembrete no Guia EPG 24h (`🔔`):** clique em programas futuros no Guia 24h para receber alerta na hora com botão *Ir para o canal*.
- **Abrir ao ligar a TV Box:** opção em **⚙ Config** (`BootReceiver`) para iniciar automaticamente como receptor dedicado.
- **Sleep Timer:** desligamento automático do player e do app em `15`, `30`, `60` ou `90` minutos.
- **Status da Conta & Aviso de Vencimento:** exibe data de expiração, status e conexões ativas em **⚙ Config**, e avisa automaticamente ao abrir o app quando a lista vence ou faltam até 3 dias.
- **Multi-servidores (Perfis):** salve e alterne entre diferentes contas/servidores Xtream Codes direto em **⚙ Config**.
- **Sincronização silenciosa 24h:** atualiza a lista em segundo plano automaticamente após 24 horas sem travar o uso.
- **Controle Parental (PIN):** bloqueie categorias +18 com um clique e proteja com PIN.
- **Atualização OTA integrada:** verifica e baixa novas versões diretamente das *Releases* do GitHub com a mesma assinatura (`streamx.keystore`), mantendo login, favoritos e histórico.

## Arquitetura & Otimização do APK
- **Linguagem:** Kotlin 1.9 + ViewBinding + Coroutines
- **Mídia:** Jetpack Media3 `1.5.0` + `org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1`
- **Banco e Imagens:** `SQLiteOpenHelper` puro (DB v4), OkHttp, Gson streaming e Coil (`RGB_565`, cache de RAM limitado a 14%)
- **APK enxuto:** compilado apenas para arquiteturas ARM (`armeabi-v7a` e `arm64-v8a`), bibliotecas nativas compactadas (`useLegacyPackaging = true`), recursos restritos a `pt`/`en`, R8/ProGuard com `shrinkResources` e ícones/banner em WebP.

## Build & Release (GitHub Actions)
Cada push de tag `v*` (ex.: `v3.1.0`) compila automaticamente o APK assinado de release e publica o `StreamX-Lite-TV.apk` junto ao `version.json` nas Releases do repositório para atualização direta no app.
