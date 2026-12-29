# Política de Segurança — MultiDock

## Modelo de Ameaças

O MultiDock expõe recursos sensíveis do smartphone (rede/internet, rádio Bluetooth, áudio, entrada HID, gamepad e tela) para um PC. Por isso, o projeto adota **segurança por padrão**:

1. **Autenticação obrigatória**:
   - O pareamento inicial usa **QR Code de uso único** (validade de 2 min) ou **código de 6 dígitos** (validade de 2 min, máximo 3 tentativas, confirmação explícita na tela do celular), emitindo um token criptográfico aleatório de **256 bits**.
   - O handshake WebSocket usa desafio-resposta **HMAC-SHA256** (`auth.challenge` → `auth.response` → `auth.ok`), evitando replay e transmissão do segredo em texto plano.
   - O proxy HTTP/CONNECT (`:8766`) exige cabeçalho `Proxy-Authorization: Basic` validado em tempo constante (`hmac.compare_digest` / `MessageDigest.isEqual`).
   - Os streams de áudio UDP (`:8767`) e 2ª tela MJPEG (`:8768`) exigem tokens efêmeros gerados por sessão.
2. **Isolamento de rede no PC**:
   - O painel local do MultiDock faz bind exclusivamente em `127.0.0.1` por padrão.
   - A API local exige cabeçalho anti-CSRF (`X-MultiDock-Session`, token efêmero gerado ao iniciar) para ações mutáveis.
3. **Fronteiras de confiança**:
   - Mensagens WebSocket maiores que `64 KiB` são rejeitadas.
   - Apenas módulos e ações registrados na allowlist são despachados.
   - O proxy Android bloqueia por padrão conexões para endereços loopback/link-local (`127.0.0.0/8`, `169.254.0.0/16`, `::1`) para evitar abuso como SSRF interno.
   - Comandos `adb` são executados sem shell (`subprocess` com lista de argumentos) e seriais são validados por regex estrita.

## Boas Práticas ao Usar

- Prefira o modo **Cabo USB (Vínculo USB / RNDIS)** em redes Wi-Fi públicas ou não confiáveis.
- Nunca faça commit de arquivos `.env`, keystores (`.jks`/`.keystore`), `keystore.properties` ou tokens no Git.

## Reportando Vulnerabilidades

Se encontrar uma falha de segurança, **não abra uma issue pública**. Reporte de forma privada pelo recurso *GitHub Security Advisories* do repositório com:

- Descrição da vulnerabilidade e impacto.
- Passos mínimos para reprodução.
- Versão/commit afetado.
