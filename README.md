# Cast Leve (APK)

App Android sem dependências externas, com duas funções:

1. **Enviar link para a TV** (DLNA, igual ao Web Video Caster): manda só o endereço do vídeo; a TV baixa e toca sozinha, e você pode fechar o app.
2. **Espelhar a tela do celular** na TV: captura a tela, codifica em H.264, serve em MPEG-TS pela rede local e manda o endereço para a TV. Aqui o app precisa continuar ligado (aparece uma notificação com o botão "Parar").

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
- Espelhamento **sem áudio** (só vídeo), com atraso de alguns segundos.
- Links do **YouTube** ainda não funcionam no app (precisa de um extrator); o `cast.py` do PC continua servindo para isso.
- Links de página comum usam um WebView invisível que pega o primeiro .mp4/.m3u8 que a página pedir.
- Se a tela girar durante o espelhamento, o tamanho do vídeo não acompanha.
