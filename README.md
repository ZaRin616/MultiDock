<div align="center">

<img src="pc-server/multidock_pc/web/logo.png" width="96" height="96" alt="MultiDock" />

# MultiDock

Use seu smartphone Android como central de telas, controle, áudio e periféricos para Windows, Smart TVs e projetores — 100% local, offline, sem conta e sem root.

[![Release](https://img.shields.io/github/v/release/ZaRin616/MultiDock?style=flat-square&color=ff002c)](https://github.com/ZaRin616/MultiDock/releases/latest)
[![License](https://img.shields.io/github/license/ZaRin616/MultiDock?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Windows%2010%2F11%20%7C%20Android%208%2B-111622?style=flat-square)](https://github.com/ZaRin616/MultiDock/releases/latest)

</div>

---

## Download

Baixe os instaladores prontos na página de [Releases](https://github.com/ZaRin616/MultiDock/releases/latest):

| Plataforma | Arquivo | Requisitos |
| :--- | :--- | :--- |
| **Windows (64-bit)** | `MultiDock-Setup-1.2.0-x64.exe` | Windows 10 ou 11 (tudo incluído no instalador) |
| **Android** | `MultiDock-1.2.0-release.apk` | Android 8.0 ou superior (sem root) |

> **Aviso do Windows SmartScreen:** por ser um projeto open-source independente, o Windows pode exibir *"O Windows protegeu o computador"*. Clique em **Mais informações** → **Executar assim mesmo**. Você pode conferir a integridade dos arquivos usando `SHA256SUMS.txt`.

---

## Início rápido

1. Instale o **MultiDock** no Windows e o **APK** no celular.
2. Abra o aplicativo nos dois dispositivos conectados na mesma rede Wi-Fi (ou via cabo USB).
3. No celular, toque em **Escanear QR Code do PC** (ou utilize o código de 6 dígitos).

> **Dica:** para evitar que o Android feche o app em segundo plano, vá em *Configurações do App → Bateria* e selecione **Sem restrições**.

---

## Recursos

### Telas e Projeção
- **Modo Dock:** projeta a imagem e o som do celular em tempo real para o monitor do PC, Smart TVs, TV Boxes, projetores ou qualquer navegador na rede — com tela cheia sem bordas, busca automática de telas no Wi-Fi e controles ocultáveis navegáveis por controle remoto ou teclado.
- **Economia e Ultra Economia:** balão flutuante discreto no canto da tela para reduzir o brilho do celular ao mínimo (**Economia**) ou apagar 100% o painel mantendo a transmissão ativa (**Ultra Economia**). Aperte **Volume + / -** ou **Power** para acender a tela novamente.
- **2ª Tela Estendida:** estende a área de trabalho do Windows para o celular em um toque, com rotação automática conforme a orientação do aparelho e suporte a toque direto.

### Controles e Entrada
- **Gamepad Xbox 360:** emula até **4 controles Xbox 360** simultâneos no Windows com mapeamento visual de botões e eixos, zona morta, sensibilidade, mira por giroscópio, gatilho rápido, vibração nos dois motores e **Modo Receptor** com tela bloqueada ou apagada.
- **Mouse e Teclado:** touchpad em tela cheia com gestos de 1 e 2 dedos e teclado remoto com atalhos e controles de mídia.

### Conectividade e Áudio
- **Áudio:** envia o som do Windows para o celular ou fone Bluetooth com ajuste de latência e qualidade.
- **Internet:** compartilha o Wi-Fi ou 4G/5G do celular com o computador em um clique ou via cabo USB.
- **Bluetooth:** encontra e conecta periféricos próximos utilizando o rádio Bluetooth do celular.

---

## Privacidade e Segurança

- **100% local e offline:** nenhuma informação sai da sua rede local — sem contas, sem nuvem e sem telemetria.
- **Conexão autenticada:** pareamento por QR Code de uso único ou código de 6 dígitos com confirmação explícita no aparelho.

Consulte [PRIVACY.md](PRIVACY.md) e [SECURITY.md](SECURITY.md) para mais detalhes.

---

<details>
<summary><strong>Estrutura do projeto e compilação (Desenvolvedores)</strong></summary>

```text
├── android-app/   # Aplicativo Android (Kotlin)
├── pc-server/     # Aplicativo Desktop Windows e servidor local (Python)
├── installer/     # Scripts de empacotamento PyInstaller e Inno Setup
└── docs/          # Especificações técnicas
```

```powershell
# Desktop (Python 3.10+)
pip install -e "./pc-server[all,dev]"
pytest pc-server/tests -v
python -m multidock_pc

# Gerar executável, instalador Windows e SHA256SUMS.txt
powershell -ExecutionPolicy Bypass -File .\installer\build_windows.ps1
```

```powershell
# Android (JDK 17 + Android SDK 34)
cd android-app
gradle assembleRelease --no-daemon
```

</details>

---

## Licença

Distribuído sob a licença **MIT** — veja [LICENSE](LICENSE) e [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

<sub>Windows, Xbox, Android e Nintendo são marcas registradas de seus respectivos proprietários. O MultiDock é um projeto independente de código aberto, sem afiliação com essas empresas.</sub>
