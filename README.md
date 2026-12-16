# Cast Leve

Dois apps Android leves para mandar vídeo e som do celular para a TV (DLNA). Eles vivem no mesmo repositório e podem ficar instalados juntos no celular.

| | **Cast Leve** (versão antiga) | **Cast Leve Web** (buscador) |
|---|---|---|
| Pasta | `app/` | `buscador/` |
| Nome no celular | Cast Leve | Cast Leve Web |
| APK (Actions) | `Compilar APK` → `castleve-apk` | `Compilar APK Buscador` → `castleve-buscador-apk` |
| Para que serve | Espelhar a tela, mandar só o áudio e enviar link | Tudo da versão antiga **mais** navegador com busca, abas e tela de controle |

Qual usar: se você só quer espelhar a tela ou o som, a versão antiga basta e é a mais simples. Se quer procurar o vídeo num navegador e mandar para a TV, use a **Cast Leve Web**, que também tem o espelhamento.

---

## Cast Leve (pasta `app/`)

App sem dependências externas, com três funções:

1. **Enviar link para a TV** (DLNA, como o Web Video Caster): manda só o endereço do vídeo; a TV baixa e toca sozinha, e você pode fechar o app.
2. **Espelhar a tela + áudio do celular**: captura a tela e o som que o celular toca, codifica em H.264 + AAC, serve em MPEG-TS pela rede local e manda o endereço para a TV. Aqui o app precisa continuar ligado (notificação com o botão "Parar").
3. **Mandar só o áudio do celular**: som em WAV/PCM, sem imagem e sem microfone: só o que o celular está tocando.

A TV é achada na rede ("Procurar TVs") ou pelo IP digitado ("Usar este IP"). Também dá para compartilhar um link de outro app (Compartilhar > Cast Leve).

## Cast Leve Web (pasta `buscador/`)

Tem as três funções acima e mais:

- **Navegador com busca**: barra de endereço/busca (DuckDuckGo, Google ou Bing), **abas**, bloqueio de pop-ups e de anúncios conhecidos, tela cheia e DNS escolhido por você (Cloudflare, Google, Quad9, AdGuard ou personalizado).
- **Reconhece o vídeo da página** (mp4, m3u8, webm, mkv, áudio, tag `<video>`) e lista no botão "Vídeos encontrados". Cada item mostra se a **TV aceita o formato** (a lista vem da própria TV).
- **Envia só o endereço** à TV, que baixa sozinha; o app pode ser fechado.
- **Se a TV não suporta o formato**, pergunta "Deseja converter?":
  - HLS (m3u8): o celular junta os pedaços e repassa, sem recodificar.
  - Outros formatos: o celular converte para H.264 + AAC.
  - Opcional: um **conversor no PC** (`buscador/conversor_pc`, precisa de Python e ffmpeg).
- **Repasse pelo celular** quando a TV recusa o link (por exemplo, https): o celular busca o arquivo e entrega em http, retomando sozinho se o site cortar a conexão.
- **YouTube**: manda o ID por DIAL e a TV abre o app YouTube dela (depende da TV aceitar DIAL).
- **Tela de controle da TV**: abre quando a TV começa a tocar, com voltar/avançar 30 s, play/pause, parar, minutos reproduzidos, volume da TV e, se parar, **o motivo** (fim do vídeo, perda de conexão com o erro, erro da TV ou último aviso do repasse). Botão **Log** com o histórico.

## Como gerar os APKs (GitHub compila para você)

1. Envie o repositório inteiro (inclusive `.github`).
2. Aba **Actions**: rode **Compilar APK** (versão antiga) e/ou **Compilar APK Buscador** (versão Web). O segundo só roda sozinho quando algo muda em `buscador/`.
3. Baixe o artefato (`castleve-apk` ou `castleve-buscador-apk`); dentro dele está o `app-debug.apk`.

Ou abra a pasta desejada no Android Studio (`Build > Build APK(s)`).

Instalar: copie o `app-debug.apk` para o celular, abra e permita "instalar apps desconhecidos". Como os dois apps têm nomes de pacote diferentes, um não substitui o outro.

## Limites (valem para os dois)

- O áudio do espelhamento precisa de Android 10+ e da permissão de áudio. Em Android 9 ou menor vai só a imagem.
- Apps que bloqueiam a captura de som (Netflix, Disney+ e outros com DRM, algumas ligações) saem mudos na TV; é limite do Android.
- Espelhar tem atraso de alguns segundos. Se o som sair fora de sincronia, ajuste `AUDIO_DELAY_US` em `MirrorService.kt`.
- O vídeo espelhado sai sempre em 16:9: com o celular deitado enche a TV; em pé aparecem faixas pretas.
- "Som só na TV" baixa o volume de mídia do celular a zero e devolve ao parar. Se o volume ficar baixo depois de o app fechar à força, é só subir de novo. O navegador não mexe no volume do celular.

Só na **Cast Leve Web**:

- Foi testado em partes (compilação e simulações). Em TV e sites reais ainda pode falhar; use o botão **Log** e a tela de controle para ver o motivo.
- A TV baixa o vídeo sozinha, sem cookies nem Referer: sites que exigem isso só funcionam pelo repasse do celular ou do PC.
- A TV usa o DNS dela; o DNS escolhido no app vale só para o navegador.
- Vídeos convertidos ao vivo não permitem avançar/voltar. Conversão no celular de vídeo pesado esquenta o aparelho.
- HLS com pedaços fMP4 (.m4s) e DASH (.mpd) só convertem no PC.
