<div align="center">

<img src="pc-server/multidock_pc/web/logo.png" width="96" height="96" alt="MultiDock" />

# MultiDock

Use seu smartphone Android como central de conectividade e periféricos para Windows — 100% local, offline, sem root e sem Modo Desenvolvedor.

[![Release](https://img.shields.io/github/v/release/ZaRin616/MultiDock?style=flat-square&color=ff002c)](https://github.com/ZaRin616/MultiDock/releases/latest)
[![License](https://img.shields.io/github/license/ZaRin616/MultiDock?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Windows%2010%2F11%20%7C%20Android%208%2B-111622?style=flat-square)](https://github.com/ZaRin616/MultiDock/releases/latest)

</div>

---

## Download

Baixe os instaladores prontos na página de [Releases](https://github.com/ZaRin616/MultiDock/releases/latest):

| Plataforma | Arquivo | Requisitos |
| :--- | :--- | :--- |
| **Windows (64-bit)** | `MultiDock-Setup-1.0.0-x64.exe` | Windows 10 ou 11 (inclui drivers ViGEmBus e Virtual Display Driver) |
| **Android** | `MultiDock-1.0.0-release.apk` | Android 8.0 ou superior (sem root, sem depuração USB) |

> **Aviso do Windows SmartScreen:** por ser um projeto open-source novo sem certificado pago, o Windows pode exibir *"O Windows protegeu o computador"*. Clique em **Mais informações** → **Executar assim mesmo**. Você pode conferir a integridade dos downloads usando `SHA256SUMS.txt`.

---

## O que o MultiDock faz

| Módulo | Descrição |
| :--- | :--- |
| **Internet** | Compartilha o Wi-Fi ou 4G/5G do celular com o PC em 1 clique (proxy local autenticado) ou via Vínculo USB (RNDIS). |
| **Bluetooth** | Usa o rádio BLE do celular para buscar e parear periféricos próximos pelo PC. |
| **Áudio** | Envia o som do Windows para o celular ou fone Bluetooth via UDP de baixa latência, com ajuste de buffer e compressão. |
| **Mouse e Teclado** | Touchpad em tela cheia (1 dedo: mover/clicar; 2 dedos: rolar/botão direito) e teclado remoto com teclas de mídia. |
| **Gamepad Xbox 360** | Emula até **4 controles Xbox 360** simultâneos no Windows com painel visual de remapeamento, sensibilidade, zona morta, mira por giroscópio e **vibração independente nos 2 motores via USB-C**. |
| **2ª Tela Estendida** | Estende a área de trabalho do Windows para o celular em 1 toque, com toque direto na tela e ajuste automático de proporção. |

---

## Como usar

1. Instale o **MultiDock** no Windows e o **APK** no celular.
2. Abra o programa nos dois aparelhos (conectados na mesma rede Wi-Fi ou via cabo USB com Vínculo USB ativado).
3. No celular, toque em **Escanear QR Code do PC** (ou use o código de 6 dígitos).

> **Dica (Xiaomi, Samsung, Realme):** em *Configurações do App → Bateria*, marque **Sem restrições** para o Android não encerrar o serviço com a tela bloqueada.

---

## Privacidade e Segurança

- **100% local e offline:** nenhum dado sai da sua rede local; sem conta, sem nuvem e sem telemetria.
- **Conexão autenticada:** pareamento por QR Code de uso único ou código de 6 dígitos com confirmação no celular, seguido de autenticação **HMAC-SHA256**.

Mais detalhes em [PRIVACY.md](PRIVACY.md), [SECURITY.md](SECURITY.md) e [docs/PROTOCOL.md](docs/PROTOCOL.md).

---

<details>
<summary><strong>Compilar a partir do código-fonte (Desenvolvedores)</strong></summary>

```powershell
# Desktop (Python 3.10+)
pip install -e "./pc-server[all,dev]"
pytest pc-server/tests -v
python -m multidock_pc

# Gerar MultiDock.exe + MultiDock-Setup.exe + SHA256SUMS.txt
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
