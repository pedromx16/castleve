# Conversor no PC (Cast Leve)

Para vídeos que a TV não toca (webm, mkv com áudio estranho, m3u8...) ou que exigem cookie/Referer.
O PC baixa o vídeo, converte para H.264 + AAC em MPEG-TS (formato que a sua TV já toca no espelhamento)
e a TV toca direto do PC. O celular só manda o pedido e pode ser fechado. **O PC precisa ficar ligado
com a janela do conversor aberta enquanto a TV toca.**

## Instalar (uma vez, Windows)
No PowerShell:
```
winget install Python.Python.3.12
winget install Gyan.FFmpeg
```
Feche e abra o PowerShell de novo.

## Ligar
```
cd C:\Users\KATHERINE\Documents\castleve\buscador\conversor_pc
python castleve_pc.py
```
A janela mostra o endereço, por exemplo `192.168.0.10:8780`. Se o Windows perguntar sobre o firewall,
permita em **redes privadas**. Placa NVIDIA: `python castleve_pc.py --encoder h264_nvenc`.

## No app
Navegador > **Ajustes > Conversor no PC**: digite o endereço da janela e escolha
- **Só se a TV recusar** (padrão): envia direto; se a TV não tocar, converte no PC sozinho.
- **Sempre converter**: sempre passa pelo PC (também resolve sites que exigem cookie/Referer).

## Observações
- Vídeo que já é H.264 comum (até 1080p) não é recodificado, só o áudio vira AAC: quase não usa CPU.
- Quando precisa recodificar, reduz para no máximo 720p (a TV é HD) e usa o x264 "veryfast".
- Como a conversão é ao vivo, a TV não consegue pular para o meio do vídeo (avançar/voltar).
- O servidor só aceita pedidos de aparelhos da sua rede local.
