# MultiDock Protocol Specification (v1)

## 1. Transporte

- **Canal de Controle**: WebSocket (UTF-8 JSON + frames binários de 24 bytes para gamepad com `TCP_NODELAY`), porta padrão `8765`.
  - **Modo USB**: Vínculo USB (RNDIS) na sub-rede USB local ou `adb forward tcp:8765 tcp:8765`.
  - **Modo Wi-Fi**: o PC conecta em `ws://<IP_CELULAR>:8765` (descoberta automática via UDP `8764`).
- **Canal de Proxy de Rede**: Proxy HTTP / HTTPS (`CONNECT`), porta padrão `8766`.
  - **Autenticação**: `Proxy-Authorization: Basic base64("multidock:<token>")`.
- **Streams de Baixa Latência**:
  - **Áudio**: UDP autenticado (`:8767`, token `stream_id` de 64 bits, PCM/μ-law 48 kHz).
  - **2ª Tela**: HTTP MJPEG autenticado (`:8768`, token efêmero de 256 bits).
  - **Pareamento QR Code**: HTTP temporário de uso único (`:8769`).

## 2. Envelope JSON (v1)

Toda mensagem trocada no canal de controle segue este formato (limite máximo: `65536` bytes):

```json
{
  "v": 1,
  "id": "uuid-ou-req-id",
  "module": "auth | core | network | bluetooth | audio | input | gamepad | screen",
  "action": "nome_da_acao",
  "payload": {}
}
```

Respostas carregam o mesmo `id` da requisição:

```json
{
  "v": 1,
  "id": "uuid-ou-req-id",
  "module": "network",
  "action": "status.result",
  "ok": true,
  "payload": {},
  "error": null
}
```

## 3. Fluxo de Autenticação (HMAC-SHA256)

Nenhuma mensagem de módulo é aceita antes de `auth.ok`:

1. **Android → PC** (logo após abrir o WebSocket):
   ```json
   {"v": 1, "id": "auth-1", "module": "auth", "action": "challenge", "payload": {"nonce": "<hex-32-bytes>"}}
   ```
2. **PC → Android**:
   `proof = HMAC_SHA256(key=token_utf8, msg=nonce_utf8).hexdigest()`
   ```json
   {"v": 1, "id": "auth-1", "module": "auth", "action": "response", "payload": {"proof": "<hex>"}}
   ```
3. **Android → PC**:
   - Sucesso: `{"v": 1, "id": "auth-1", "module": "auth", "action": "ok", "ok": true, "payload": {"device": "Pixel", "modules": ["network", "bluetooth"]}}`
   - Falha: fecha a conexão com código `4001` (Unauthorized).

### Pareamento Inicial por Código de 6 Dígitos

Para evitar copiar tokens manualmente no primeiro uso:

1. O usuário toca em **Parear PC** no Android → o app gera um código numérico de **6 dígitos** (válido por 120s, máximo 3 tentativas).
2. Ao receber `auth.challenge`, o PC envia:
   ```json
   {"v": 1, "id": "pair-1", "module": "auth", "action": "pair_request", "payload": {"code": "482917", "client_name": "MEU-PC"}}
   ```
3. O Android valida o código em tempo constante e exibe um diálogo de confirmação (**Permitir / Recusar**) na tela do celular.
4. Ao confirmar, o Android responde `auth.pair_ok` com o `token` definitivo de 256 bits (salvo localmente no PC e no Android para reconexões automáticas via HMAC-SHA256) e já promove a conexão atual para autenticada.

## 4. Módulos v1

### `core`
- `ping` → `pong` (keepalive e medição de latência).
- `capabilities` → lista de módulos ativos no dispositivo Android.

### `network`
- `status` → retorna tipo de transporte ativo (`wifi`, `cellular`, `none`), SSID (quando permitido), estado do proxy local (`running`, `port`), e estado do USB tethering.
- `proxy.start` / `proxy.stop` → liga ou desliga o proxy HTTP/CONNECT autenticado no Android.
- `tethering.open_settings` → abre a tela nativa de Vínculo USB no Android para ativação com 1 toque.

### `bluetooth`
- `status` → estado do adaptador Bluetooth do Android (`enabled`, `ble_supported`).
- `scan.start` (`{"duration_ms": 5000}`) → inicia varredura BLE e retorna/transmite dispositivos encontrados (`address`, `name`, `rssi`).
- `scan.stop` → interrompe a varredura BLE.
- `gatt.connect` (`{"address": "AA:BB:CC:DD:EE:FF"}`) → conecta a um periférico BLE e descobre serviços.
- `gatt.disconnect` (`{"address": "AA:BB:CC:DD:EE:FF"}`) → desconecta o periférico BLE.
