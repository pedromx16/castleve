# Cast Leve (APK)

App Android sem dependências externas, com duas funções:

1. **Enviar link para a TV** (DLNA, igual ao Web Video Caster): manda só o endereço do vídeo; a TV baixa e toca sozinha, e você pode fechar o app.
2. **Espelhar a tela + áudio do celular** na TV: captura a tela e o som que o celular toca, codifica em H.264 + AAC, serve em MPEG-TS pela rede local e manda o endereço para a TV. Aqui o app precisa continuar ligado (aparece uma notificação com o botão "Parar").
3. **Mandar só o áudio do celular para a TV** (sem imagem): manda o som em WAV/PCM, formato que as TVs entendem. Não usa o microfone: só o que o celular está tocando.

4. **Navegador com busca** (botão "Navegar e buscar vídeos"): busca na web, abre páginas, **reconhece o vídeo** que a página carrega (mp4, m3u8, webm, mpd, áudio, ou tag `<video>`), e o botão "Enviar para a TV" manda só o endereço por DLNA. Depois de enviado dá para **fechar o app**: a TV baixa sozinha. O app confere por alguns segundos se a TV começou e avisa se ela recusou.
   - **DNS** (Ajustes): Sistema, Cloudflare, Google, Quad9, AdGuard ou personalizado (IPs ou URL DoH). Usa DNS sobre HTTPS e, se falhar, UDP, e por último o DNS do Android. Funciona com um proxy local em 127.0.0.1 ligado ao WebView; só vale para a navegação dentro do app.
   - **YouTube**: o app manda o ID do vídeo por DIAL e a TV abre o app YouTube dela. Não foi testado em TV real; depende de a TV aceitar DIAL.
   - **Conversor no PC** (opcional, pasta `conversor_pc`): quando a TV recusa o formato, o PC converte para H.264+AAC e a TV toca de lá; também manda o cookie/Referer que o site pede. Veja `conversor_pc/LEIA-ME.md`.
   - **Conversão no próprio celular** (sem PC): se não houver PC configurado, o celular converte sozinho num serviço com notificação "Parar". HLS (.m3u8 com pedaços .ts) só é repassado como um fluxo TS, sem recodificar. Outros formatos (webm, mkv, etc.) são decodificados e recodificados em H.264+AAC pelo codificador do aparelho.
   - **A lista mostra o que a TV aceita**: o app lê os formatos que a própria TV declara (DLNA GetProtocolInfo) e marca cada vídeo com ✓ (a TV toca), ⟳ (a TV não toca, dá para converter), ✗ ou ?. Ao tocar num vídeo que a TV não suporta, pergunta "Deseja converter?" (modo configurável em Ajustes: nunca / perguntar / sempre / automático).
   - **Visual estilo Chrome** (claro ou escuro, conforme o tema do celular): barra de cima com [⌂ início] [endereço ☆] [nº de abas] [⋮ menu].
   - **Abas**: toque no quadradinho com o número para abrir a **grade de abas** (miniaturas, × para fechar, **+** para nova aba, busca "Pesquise nas abas", ⋮ > Fechar todas). Máximo 8. Links que abrem em nova janela viram uma aba; ao fechar, volta para a aba de origem.
   - **Página inicial** (aba nova ou ⌂): campo de busca, **atalhos** (seus favoritos, 4 por linha; toque abre, segurar abre as opções; "+" adiciona) e **Continuar de onde parou** (últimas páginas). O menu ⋮ tem **Histórico** (50 páginas, com Limpar).
   - **Faixa do título**: os botões **📺 (TV)** e **⋮ (menu)** ficam sempre à vista, e embaixo do título aparece o estado da TV: "● Conectada: nome (IP)" (verde), "Conectando..." (amarelo) ou "Sem resposta" (vermelho).
   - **Escolher a TV**: 📺 procura as TVs do Wi-Fi e mostra a lista com **nome e IP**; também dá para **digitar o IP**. Ao escolher, o app conecta, confere que a TV responde e lê os formatos que ela toca.
   - **Enviar sem TV escolhida**: ao tocar num vídeo da lista, o app procura a TV, conecta e **envia em seguida**, tudo na mesma operação.
   - **HLS (.m3u8) pelo celular**: o app não converte, ele **repassa** os pedaços de vídeo à TV em um fluxo só. Agora manda o **Referer e o Origin do site do player** (os mesmos que o navegador usou, e não só os da aba), corta o falso cabeçalho que alguns sites põem na frente dos pedaços e, na janela do andamento, mostra o que achou: quantos pedaços, se tem criptografia, e os códecs (ex.: "vídeo H.264, áudio AAC"). Se falhar, diz o motivo (site bloqueou, link expirou, fMP4, HEVC).
   - **Vídeo longo não cai mais por um pedido estranho**: o repasse só atende pedidos de vídeo (GET/HEAD); qualquer outro (ex.: "AUTH") é recusado sem mexer no que está tocando. Se a TV reconectar no meio, o HLS **continua do pedaço onde estava** em vez de recomeçar do zero.
   - **Vídeos que "não achavam o servidor"** ("Unable to resolve host ..."): o navegador abre o site com o DNS seguro dos Ajustes, mas o repasse usava só o DNS do celular, e a operadora bloqueia o domínio de alguns CDNs. Agora, se o DNS do celular não achar o servidor do vídeo, o repasse usa um DNS seguro (DoH) só para aquele servidor. O DNS do sistema também ganhou reserva em DoH (Cloudflare, depois Google).
   - **Reforço do som sem derrubar a TV**: a TV Samsung derruba a conexão se demora a receber dados. Por isso o 1º pedaço vai sem reforço (o reforço entra a partir do 2º), o codec não espera à toa por quadro, e se o celular não der conta de refazer o som em tempo real (bateria fraca, economia de energia) o reforço desliga sozinho e avisa.
   - **Envio mais resistente a TV "ocupada" (erro 701)**: antes de mandar, o app para qualquer sessão que tenha ficado presa na TV; depois do endereço, espera a TV terminar de abrir (estado TRANSITIONING) antes de mandar tocar, e insiste com calma; na 3ª falha recomeça do zero (para e manda o endereço de novo). Um vídeo novo também começa do primeiro pedaço, e não de onde o anterior parou.
   - **Som dos vídeos: reforço e nivelador** (Controle da TV; no espelhamento, na tela inicial):
     - **Reforço** (100% a 300%): o celular refaz o áudio AAC do vídeo com mais ganho. Um **limitador suave** segura os picos, então não vira chiado/estouro.
     - **Nivelar o volume automaticamente**: sobe sozinho o que está baixo (voz) até um nível confortável, deixa em paz o que já está alto e baixa na hora se vier uma explosão. A barra passa a ser a "força máxima" do nivelador.
     - Áudio **5.1** é convertido para estéreo automaticamente (muita TV toca só os canais da frente e a voz, que fica no canal central, some). A janela do andamento mostra o áudio do vídeo (ex.: "áudio AAC (5.1, 48 kHz)").
     - Funciona em: vídeos HLS (.m3u8) repassados, arquivos convertidos no celular e espelhamento. Aceita AAC-LC e HE-AAC. O vídeo e o relógio passam sem mexer; se algo falhar, o app volta a repassar o áudio original.
     - Não funciona em: áudio AC-3/E-AC-3 (o Android não decodifica) e arquivos que a TV toca direto, sem passar pelo celular. Nesses, só o volume da TV.
     - Ajuste **antes** de enviar o vídeo: vale desde o início. Durante o vídeo, vale só para os próximos pedaços (alguns segundos, às vezes mais por causa da fila da TV).
   - **Volume da TV**: o Controle da TV tem barra e botões 🔉 −10 / 🔊 +10, que mudam o volume da própria TV pela rede (a TV precisa aceitar). No espelhamento há também o **Reforço do som** (100% a 300%); acima de ~200% pode distorcer.
   - O "Por que parou" do controle só considera os últimos eventos (não um erro antigo do começo) e avisa quando o vídeo simplesmente terminou.
   - Links iguais com tokens diferentes (a mesma lista m3u8 pedida várias vezes) aparecem **uma vez só**, com o link mais novo.
   - **Janela do andamento**: ao conectar ou enviar abre uma janela com cada passo (procurando, conectando, verificando o vídeo, enviando, esperando a TV tocar, conversão) e o resultado final; no fim, o botão "Controle remoto".
   - **Favoritos**: a estrela ☆/★ no endereço salva o site e ele vira atalho na página inicial.
   - **Girar a tela não perde nada**: o navegador não é recriado ao girar (abas, página e busca continuam).
   - **Bloqueio de anúncios**: lista maior de redes de anúncio/popunder (por domínio), regras para `ads.`/`adserver.`, e esconde faixas de anúncio na página. Anúncios conhecidos são bloqueados (por nome de site e por formato de endereço, ex.: `afu.php?zoneid=`); um toque na página que tenta trocar **a aba inteira** por outro site (sem ser um link para ele) também abre em aba própria; um pop-up de outro site que passar abre **em aba própria**, na frente: toque em × (ou no botão Voltar do celular) e você volta para a sua página. Pode desligar em Ajustes.
   - Também: escolha do buscador e "site de computador".

A TV pode ser achada na rede ("Procurar TVs") ou pelo **IP** digitado ("Usar este IP").
Também dá para compartilhar um link de outro app (Compartilhar > Cast Leve).

## Como gerar o APK

### Opção A: GitHub compila para você (não precisa instalar nada)
1. Crie um repositório no GitHub e envie esta pasta inteira (inclusive `.github`).
2. Abra a aba **Actions**, rode **Compilar APK** (ou espere o push terminar).
3. Quando acabar, baixe o artefato **castleve-apk** (dentro dele está `app-debug.apk`).

### Opção B: Android Studio
Abra a pasta como projeto, espere o Gradle sincronizar e use **Build > Build APK(s)**.
O arquivo sai em `app/build/outputs/apk/debug/app-debug.apk`.

## Instalar no celular
Copie o `app-debug.apk`, abra e permita "instalar apps desconhecidos" quando o Android pedir.

## Limites desta primeira versão
- O áudio precisa de **Android 10+** e da permissão de áudio (o app pede). Em Android 9 ou menor vai só a imagem.
- Apps que bloqueiam a captura de som (Netflix, Disney+ e outros com DRM, algumas ligações) saem **mudos** na TV; é limite do Android.
- Atraso de alguns segundos (a TV enche o buffer antes de tocar). Se o som sair fora de sincronia com a imagem, ajuste `AUDIO_DELAY_US` em `MirrorService.kt`.
- Links do **YouTube** só funcionam pelo navegador (DIAL, ver acima); o link colado em "Enviar link para a TV" ainda não.
- A TV baixa o vídeo sozinha, sem cookies nem Referer: sites que exigem isso aparecem na lista, mas a TV recusa. Para esses seria preciso um relé no celular (app aberto).
- A TV usa o DNS dela, não o do app. Para mudar, configure o DNS na TV ou no roteador.
- m3u8 (HLS) e webm podem não tocar numa TV antiga; mp4 H.264/AAC é o mais seguro.
- Links de página comum usam um WebView invisível que pega o primeiro .mp4/.m3u8 que a página pedir.
- O vídeo sai sempre em 16:9: com o celular deitado enche a TV; em pé aparecem faixas pretas dos lados.
- "Som só na TV" baixa o volume de mídia do celular a zero e devolve ao parar. Se o volume ficar baixo depois de o app fechar à força, é só subir de novo.
