# Política de Privacidade — MultiDock

**Última atualização:** Dezembro de 2026

O **MultiDock** foi projetado com privacidade por padrão (**100% local e offline**):

1. **Nenhuma coleta de dados**: O MultiDock **não coleta, não armazena em nuvem, não analisa e não compartilha** nenhum dado pessoal, telemetria, histórico de uso, áudio, imagem de tela ou entrada de teclado/mouse/gamepad com o desenvolvedor ou terceiros.
2. **Processamento exclusivamente local**: Toda comunicação ocorre diretamente entre o seu celular Android e o seu computador Windows na sua rede local (Wi-Fi) ou via cabo USB.
3. **Armazenamento local**: Apenas a chave de pareamento gerada localmente (`~/.multidock/` no PC e `SharedPreferences` no Android) e preferências do usuário (como mapeamento de gamepad) são salvas nos próprios dispositivos.
4. **Permissões do Android**:
   - **Câmera (`CAMERA`)**: usada exclusivamente para ler o QR Code de pareamento local exibido no seu PC. Nenhuma foto ou vídeo é gravado ou enviado.
   - **Bluetooth (`BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`)**: usada para a ponte BLE entre periféricos próximos e o seu PC.
   - **Serviço em primeiro plano (`FOREGROUND_SERVICE_DATA_SYNC`) e Notificações**: mantém a conexão local estável com o PC enquanto você usa áudio, rede, mouse, teclado, gamepad ou 2ª tela.
   - **USB Host**: usada apenas quando você autoriza explicitamente um controle USB-C conectado ao celular para leitura direta e vibração nos dois motores.
