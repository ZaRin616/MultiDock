# Política de Segurança — MultiDock

## Versões Suportadas

| Versão | Suporte de Segurança |
| :--- | :---: |
| `1.2.x` | ✅ Suportada |
| `< 1.2` | ❌ Atualize para a versão mais recente |

## Princípios de Segurança

O MultiDock foi projetado para operar exclusivamente na sua rede local ou via cabo USB:

- **Pareamento explícito:** toda conexão exige aprovação via QR Code temporário de uso único ou código de 6 dígitos confirmado diretamente no celular.
- **Sem servidores externos:** nenhum dado, credencial, áudio ou imagem de tela é enviado para a internet ou para serviços de terceiros.
- **Isolamento local:** o painel do computador aceita conexões apenas da própria máquina e todos os fluxos entre celular e PC exigem autenticação por sessão.

### Boas práticas recomendadas

- Em redes Wi-Fi públicas ou compartilhadas, prefira usar conexão via **cabo USB**.
- Mantenha o MultiDock atualizado para a versão mais recente disponível em [Releases](https://github.com/ZaRin616/MultiDock/releases/latest) e verifique os arquivos com `SHA256SUMS.txt`.

## Reportando Vulnerabilidades

Se você identificar qualquer problema de segurança, **não abra uma issue pública**.

Envie um relato privado utilizando o recurso **GitHub Security Advisories** deste repositório contendo:

- Descrição clara do problema e possível impacto.
- Passos mínimos para reprodução.
- Versão do MultiDock e sistema operacional (Windows / Android).

Analisaremos o relato o mais rápido possível e coordenaremos a correção antes de qualquer divulgação pública.
