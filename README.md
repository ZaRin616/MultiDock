<div align="center">

<img src="pc-server/multidock_pc/web/logo.png" width="96" height="96" alt="MultiDock" />

# MultiDock

Transforme seu smartphone Android em uma central completa de periféricos, áudio, controle e telas para Windows — 100% local, offline, sem conta e sem necessidade de root.

[![Release](https://img.shields.io/github/v/release/ZaRin616/MultiDock?style=flat-square&color=ff002c)](https://github.com/ZaRin616/MultiDock/releases/latest)
[![License](https://img.shields.io/github/license/ZaRin616/MultiDock?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Windows%2010%2F11%20%7C%20Android%208%2B-111622?style=flat-square)](https://github.com/ZaRin616/MultiDock/releases/latest)

</div>

---

## Download

Baixe os instaladores prontos na página de [Releases](https://github.com/ZaRin616/MultiDock/releases/latest):

| Plataforma | Arquivo | Requisitos |
| :--- | :--- | :--- |
| **Windows (64-bit)** | `MultiDock-Setup-1.2.0-x64.exe` | Windows 10 ou 11 (inclui drivers e ferramentas necessárias) |
| **Android** | `MultiDock-1.2.0-release.apk` | Android 8.0 ou superior (sem root) |

> **Aviso do Windows SmartScreen:** por ser um projeto open-source independente sem assinatura comercial, o Windows pode exibir *"O Windows protegeu o computador"*. Clique em **Mais informações** → **Executar assim mesmo**. A integridade de todos os arquivos pode ser verificada via `SHA256SUMS.txt`.

---

## Recursos

| Módulo | O que oferece |
| :--- | :--- |
| **Modo Dock (Celular → PC / TV / Projetor)** | Projeta a tela e o áudio do celular em **60 FPS por hardware (H.264)** para o monitor do PC, Smart TVs, TV Boxes, projetores ou qualquer navegador na rede, com tela cheia sem bordas e **Modo Economia** discreto. |
| **2ª Tela Estendida (PC → Celular)** | Estende a área de trabalho do Windows para o celular em um toque, com rotação automática conforme a orientação do aparelho e suporte a toque direto na tela. |
| **Gamepad Xbox 360** | Emula até **4 controles Xbox 360** simultâneos no Windows com mapeamento visual completo de botões e eixos, zona morta, sensibilidade, mira por giroscópio, gatilho rápido, vibração dual-motor e **Modo Receptor** com tela bloqueada. |
| **Áudio** | Transmite o áudio do Windows para o celular ou fone Bluetooth via UDP de baixa latência, com controle de buffer e qualidade. |
| **Mouse e Teclado** | Touchpad em tela cheia com gestos multitoque e teclado remoto com teclas de função e controles de mídia. |
| **Internet** | Compartilha a conexão Wi-Fi ou móvel (4G/5G) do celular com o computador em um clique ou via cabo USB. |
| **Bluetooth** | Utiliza o rádio BLE do celular para localizar e conectar periféricos próximos diretamente pelo PC. |

---

## Modo Turbo (Opcional)

O MultiDock funciona normalmente no Wi-Fi ou cabo USB para qualquer usuário, sem precisar ativar opções avançadas.

Caso o aparelho esteja com **Depuração USB** ou **Depuração por Wi-Fi** ativa, o MultiDock detecta automaticamente e habilita recursos adicionais:

- **Desligamento físico da tela no Modo Economia e Modo Receptor:** apaga 100% o painel do celular mantendo a imagem em 60 FPS no PC, TV ou projetor (inclusive direto pelo celular via Depuração por Wi-Fi local, sem precisar de PC; basta apertar **Volume** ou **Power** para reativar).
- **Qualidade Full HD 1080p / 16 Mbps no cabo USB:** aumenta automaticamente a resolução e taxa de bits do Modo Dock via túnel USB direto.
- **Interação direta pelo PC:** clique e arraste na janela do Modo Dock no computador para controlar menus e aplicativos do celular.
- **Descoberta automática via mDNS:** localiza a Depuração por Wi-Fi na rede local sem precisar digitar IP ou porta manualmente.

---

## Como usar

1. Instale o **MultiDock** no Windows e o **APK** no Android.
2. Abra o aplicativo nos dois dispositivos conectados à mesma rede Wi-Fi ou via cabo USB.
3. No celular, toque em **Escanear QR Code do PC** (ou utilize o código de 6 dígitos).

> **Dica (Xiaomi, Samsung, Realme e RedMagic):** em *Configurações do App → Bateria*, selecione **Sem restrições** para manter o serviço ativo em segundo plano.

---

## Privacidade e Segurança

- **100% local e offline:** todo o tráfego permanece na sua rede local ou cabo USB — sem servidores externos, sem contas e sem telemetria.
- **Pareamento autenticado:** QR Code de uso único ou código de 6 dígitos com confirmação explícita no celular e autenticação **HMAC-SHA256**.

Consulte [PRIVACY.md](PRIVACY.md), [SECURITY.md](SECURITY.md) e [docs/PROTOCOL.md](docs/PROTOCOL.md) para detalhes técnicos.

---

<details>
<summary><strong>Compilar a partir do código-fonte</strong></summary>

```powershell
# Desktop (Python 3.10+)
pip install -e "./pc-server[all,dev]"
pytest pc-server/tests -v
python -m multidock_pc

# Gerar MultiDock.exe, MultiDock-Setup.exe e SHA256SUMS.txt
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
