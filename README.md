# StreamX TV v2.0 — Interface Estilo SKY para TV Box (Ultra-Fluida)

Atualização v2.0 com interface completa inspirada na **SKY TV**, mantendo o consumo baixíssimo de RAM:

- **Guia EPG ao vivo na grade de canais:** exibe número do canal, logo, **programa atual**, **horário**, **barra de progresso em tempo real** e **próximo programa** com carregamento sob demanda (cache LRU de ~50 KB, sem travar a rolagem).
- **Mini-Player embutido (Estilo SKY):** clique 1x no canal para assistir na janela ao lado enquanto navega na grade; clique 2x (ou em **Tela Cheia**) para expandir.
- **Filmes e Séries em Grade de Pôsteres (4 colunas):** sinopse/nota sob demanda nos filmes e abas de **Temporadas** nas séries.
- **Player em Tela Cheia com Banner SKY:** mostra Agora + Barra de Progresso + A Seguir, zapping com Cima/Baixo, seleção de Áudio e Legendas.
- **Auto-Updater OTA:** usa a mesma chave `app/streamx.keystore` da v1.0, então ao subir no seu repositório `welingtonaquino-png/stream`, o app na TV Box detecta a v2.0 e se atualiza sozinho!
