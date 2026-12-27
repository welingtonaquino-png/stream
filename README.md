# Welington IPTV Player

Player IPTV nativo (**Xtream Codes + M3U/M3U8**) ultra-fluido em **Kotlin + LibVLC 3.6.5 + SQLite**, projetado para rodar liso em **Android TV Box** de pouca memória RAM e se adaptar automaticamente ao **Modo Mobile** em celulares Android.

## Principais Recursos (v4.8.2)

### Interface, Navegação & Desempenho
- **Visual TV por Assinatura (SKY / Claro TV+):** tela cheia instantânea (0 ms, sem tela preta) com **faixa inferior translúcida estilo SKY** (número do canal, logo, programa atual, barra de progresso, *A seguir* e relógio), **Mini-Guia lateral transparente** sobre o vídeo (tecla **◀** com troca rápida de categorias) e aba **GUIA TV** com grade de programação horizontal, linha de status *AGORA* e barra de atalhos do controle no rodapé.
- **Layout 3 Zonas na TV Box:** categorias à esquerda, guia de canais com EPG ao vivo no centro e painel de pré-visualização com Mini-Player à direita.
- **Modo Mobile com Barra Inferior:** detecta celulares automaticamente, libera orientação retrato/paisagem, exibe barra de navegação inferior para o polegar (**Ao Vivo**, **Filmes**, **Séries**, **Favoritos**, **Continuar**), seletor compacto de categorias e grade adaptativa.
- **Scroll Fluido 60fps & Foco D-Pad Travado:** selos em cache sem alocação por frame, busca de EPG/logos/preview com debounce inteligente ao rolar rápido, páginas de 100 itens com pré-carregamento antecipado e bloqueio de foco D-Pad para que a seta para baixo nunca volte ao início da lista.
- **Cards de Capas & Hero Card de Séries:** pôsteres arredondados com gradiente inferior, animação suave de zoom no foco D-Pad, barra de progresso visual em filmes/séries iniciados e cabeçalho Hero Card com capa, sinopse e contagem de temporadas/episódios na tela de séries.
- **Fallback Inteligente de Capas e Logos:** limpeza automática de prefixos IPTV (`BR |`, `4K`, `FHD`, `DUB/LEG`, etc.), busca em cascata gratuita (**iTunes BR/US → Wikipedia PT/EN → TVMaze** para filmes e séries; catálogo com +115 canais + detecção automática no `tv-logos` para TV ao vivo) e selos monograma coloridos com iniciais quando não houver imagem disponível.
- **Tela de Configurações em 5 Seções:** painel dedicado em tela cheia (barra lateral na TV Box / abas no topo no celular) com cartões visuais, descrições e atualização instantânea para **Player & Áudio**, **Aparência**, **TV Box & Automação**, **Conta & Sync** e **Segurança & Sistema** (incluindo limpeza de cache de capas/logos).
- **Temas Visuais & Tamanho da Fonte:** escolha entre **Azul Sky**, **AMOLED Preto Puro** e **Cinema Vermelho** (com cores de destaque dinâmicas) e ajuste o tamanho da fonte (`Normal`, `+15%`, `+30%`) em **⚙ Config**.
- **Organização & Busca Global (`Tudo`):** segure **OK** em categorias para **Fixar no topo (📌)** ou **Ocultar**, busque simultaneamente em TV, Filmes e Séries no SQLite, alterne ordenação **Padrão / A–Z** e acesse o histórico dos últimos 10 canais.

### Player 100% LibVLC, Áudio & Vídeo
- **Motor Nativo LibVLC 3.6.5:** decodificação universal de vídeo e áudio (AC-3, E-AC-3, DTS, TrueHD, Opus, FLAC, MP2, H.264/HEVC) com suporte a fluxos `.ts`, `.m3u8`, VOD e séries, sem depender de ExoPlayer/Media3.
- **Nivelador de Volume (Anti-Pico):** proteção em dupla camada contra comerciais e canais com som estourado — compressor/normalizador em tempo real no LibVLC (`compressor:normvol`, API 21+) combinado com `DynamicsProcessing` Limiter no Android 9+, ajustável em **⚙ Config** (`Forte`, `Suave`, `Desligado`).
- **Barra Superior Enxuta + Menu `⚙ Mais`:** mantém na barra principal apenas os atalhos essenciais (`★`, `Canais`, `Áudio`, `Legendas`, `🔒`, `⚙ Mais`), agrupando opções avançadas (**Protocolo TS/HLS**, **Multi-Tela 2x**, **Canal Anterior**, **Recentes**, **Formato de Tela**, **Info Técnica** e **Player Externo**).
- **Multi-Tela (2x Ao Vivo):** assista a dois canais ao vivo simultaneamente com troca rápida de áudio entre as telas.
- **Bloqueio de Tela (`🔒`):** trava toques acidentais durante a reprodução no celular ou tablet com botão flutuante de desbloqueio.
- **Sincronização de Áudio/Legendas e Legendas Externas:** ajuste fino de atraso (`±0,5s`) em áudio e legendas, além de carregamento de arquivos `.srt`, `.ass` e `.vtt` locais ou por URL.
- **Velocidade & Próximo Episódio Automático:** controle de velocidade (`0.75x` a `2.0x`) em Filmes/Séries e cartão de contagem regressiva de 10s para iniciar o próximo episódio automaticamente.
- **Zapping, Reconexão & Gestos:** `CH+`/`CH-`, dígitos `0–9`, tecla `0` para **Canal Anterior (Recall)**, reconexão progressiva automática em 4 tentativas, gestos de brilho/volume/avanço ±10s no celular e **Picture-in-Picture (PiP)**.

### Login, Pareamento Wi-Fi & Automação
- **Suporte Xtream Codes e M3U/M3U8:** entre com servidor/usuário/senha ou diretamente via link de playlist M3U.
- **Pareamento Local via QR Code (TV ↔ Celular):** escaneie o QR Code na tela de login da TV Box pelo celular na mesma rede Wi-Fi para enviar credenciais Xtream ou lista M3U — incluindo **favoritos, categorias fixadas/ocultas e histórico de reprodução**.
- **Atualização OTA Integrada (Inclusive Antes do Login):** verifica e baixa novas versões diretamente das *Releases* do GitHub tanto na tela de login quanto na tela principal, preservando a mesma assinatura (`streamx.keystore`), login, favoritos e histórico.
- **Catálogo & Rotina:** Continuar Assistindo com episódios vistos (`✓`), lembretes no Guia EPG 24h (`🔔`), inicialização automática ao ligar a TV Box (`BootReceiver`), Sleep Timer, aviso de vencimento da conta, multi-servidores (Perfis), sincronização silenciosa 24h e Controle Parental por PIN.

## Arquitetura & Otimização do APK
- **Linguagem:** Kotlin 1.9 + ViewBinding + Coroutines (`compileSdk = 35`, `targetSdk = 34`, `minSdk = 21`)
- **Mídia:** `org.videolan.android:libvlc-all:3.6.5`
- **QR Code / Pareamento Local:** ZXing Android Embedded `4.3.0` + `core:3.3.3` + servidor HTTP local em socket puro
- **Banco e Imagens:** `SQLiteOpenHelper` puro, OkHttp `4.12.0`, Gson `2.11.0` e Coil `2.7.0`
- **APK otimizado:** compilado para arquiteturas ARM (`armeabi-v7a` e `arm64-v8a`), ícones/banner em WebP e R8/ProGuard com `shrinkResources`.

## Build & Release (GitHub Actions)
Cada push na branch `main` (ou tag `v*`) compila automaticamente o APK assinado de release (`app/streamx.keystore`) e publica o `StreamX-Lite-TV.apk` junto ao `version.json` nas *Releases* do repositório para atualização direta no app.
