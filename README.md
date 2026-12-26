# StreamX Lite TV — Player IPTV Nativo para TV Box (Kotlin + Media3 + Auto-Updater)

Player IPTV para **Xtream Codes** projetado especificamente para **TV Box Android com pouca memória RAM (1–2 GB)**, com navegação por controle remoto (D-pad), troca rápida de canais e **atualizador automático integrado via GitHub Releases**.

## Recursos & Otimizações
- **Interface TV Box em 2 colunas (paisagem):** menu lateral + categorias à esquerda e lista paginada à direita com foco destacado para controle remoto.
- **Zapping no controle remoto:** durante a reprodução Ao Vivo, aperte **Cima / Baixo** (ou `CH+ / CH-`) para trocar de canal instantaneamente.
- **Consumo mínimo de RAM (~30–60 MB):** Android nativo em Kotlin + XML (sem WebView), streaming JSON direto para SQLite (`JsonReader`), paginação de 60 itens por vez, imagens em `RGB_565` (120x120) e buffer do Media3 limitado a **12 MB**.
- **Atualizador Automático (OTA):** ao abrir o app (ou clicar em **Atualizar App**), ele consulta o seu repositório no GitHub Releases, baixa o novo APK com barra de progresso e abre o instalador sem apagar seu login ou favoritos (todos os builds usam a mesma chave `app/streamx.keystore`).

## Como compilar e ativar o Auto-Updater (passo a passo)
1. Crie um repositório **Público** no [GitHub](https://github.com/new) (precisa ser público para a TV Box baixar a atualização sem precisar de token; suas credenciais de IPTV **nunca** ficam no código — você digita direto na TV Box).
2. Envie todos os arquivos deste `.zip` para a raiz do repositório (incluindo `.github/workflows/build-apk.yml` e `app/streamx.keystore`).
3. O GitHub Actions vai compilar automaticamente o `StreamX-Lite-TV.apk` já apontando para o seu repositório e publicar na aba **Releases**.
4. Baixe o `StreamX-Lite-TV.apk` da primeira Release e instale na sua TV Box.
5. **Nas próximas atualizações:** basta editar o código no GitHub e fazer push (ou rodar **Actions → Build & Release StreamX Lite TV APK → Run workflow**). Na próxima vez que você abrir o app na TV Box, ele avisa que há nova versão e se atualiza sozinho!
