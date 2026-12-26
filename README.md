<p align="center"><img src="public/favicon.png" width="120" alt="Ícone do Gamepad Bridge"></p>

# Gamepad Bridge

![Versão](https://img.shields.io/badge/vers%C3%A3o-0.5.0-brightgreen)
![Android](https://img.shields.io/badge/Android-11%2B-3DDC84?logo=android&logoColor=white)
![Sem root](https://img.shields.io/badge/root-n%C3%A3o%20precisa-blue)
![Licença](https://img.shields.io/badge/licen%C3%A7a-MIT-lightgrey)

**Criado por @xulthikrorth e consertado por [Kevin Christopher da Silva Veiga (KCVeiga)](https://github.com/KCVeiga).**
https://github.com/xulthikrorth-hue/gamepad-bridge/commits?author=xulthikrorth-hue
Um app Android que cria um controle virtual **Xbox One** ou **DualShock 4** usando o
[Shizuku](https://shizuku.rikka.app/) e o `uinput` do próprio Android — **sem root**.
Assim, jogos que só aceitam controles oficiais passam a reconhecer o seu controle
(no caso do autor, um **GameSir X5 Lite**) e ligam o suporte a gamepad.

> **Status: funcionando.** A versão **0.5.0** foi confirmada pelo autor no aparelho
> dele em 26/12/2026: **COD Mobile** com o forwarding desligado (modo âncora) e
> **Moonlight** com o forwarding ligado. Ainda é um projeto pessoal, então espere
> arestas — mas o caminho principal está de pé.

Este repositório tem duas partes:

| Parte | Pasta | O que é |
|-------|-------|---------|
| **App Android** | `app/` | O projeto de verdade. Faz a ponte (bridge). |
| **Companion web** | `src/`, `public/` | Uma página React que visualiza os inputs do controle e mostra as mensagens do `uinput` e um script auxiliar. Roda no navegador, então **não faz ponte nenhuma sozinha**. |

---

## 👤 Autor / Criador

**Kevin Christopher da Silva Veiga** — [@KCVeiga](https://github.com/KCVeiga) —
https://github.com/xulthikrorth-hue/gamepad-bridge/commits?author=xulthikrorth-hue
xulthikrorth repo

A correção da versão 0.5.0 (a troca de arquitetura descrita mais abaixo) foi feita com
a ajuda do **Jarvis**, o assistente de IA pessoal do Kevin, a pedido dele. O Jarvis
ajudou no código da correção;

---

## ⚠️ Aviso — leia antes de usar

**Use este software por sua conta e risco.**

- Alguns jogos e serviços proíbem emular ou alterar dispositivos de entrada, e alguns
  podem detectar isso. **O autor não é responsável se você for banido, suspenso,
  restringido ou penalizado** em qualquer jogo, serviço ou conta por usar este software.
- Este software é fornecido **"como está" ("as is"), sem garantia de nenhum tipo**.
  O autor não se responsabiliza por danos, perda de dados, contas ou progresso perdidos,
  nem por qualquer outra consequência do uso.
- Você é responsável por verificar os termos de serviço de cada jogo em que for usar
  e por decidir se vai usar.
- Este projeto **não é afiliado, endossado ou patrocinado** por Microsoft, Sony,
  Activision, GameSir, pelo projeto Shizuku nem por nenhuma publicadora de jogos.
  Xbox, PlayStation, DualShock e outros nomes são marcas dos seus respectivos donos
  e são usados aqui só para descrever compatibilidade.
- É um projeto pessoal e **não foi feito para dar vantagem injusta a ninguém.
  Não use para trapacear (cheat).**

Isto não é aconselhamento jurídico. Parte do app foi feita com ajuda de IA generativa.

---

## 🧠 Como funciona

```
┌─────────────────────────────┐        Shizuku (uid shell 2000)
│  Gamepad Bridge (app)       │  ───────────────────────────────┐
│  MainActivity               │   IShizukuService.newProcess    │
│  - UI, permissão, log       │                                 ▼
└──────────────┬──────────────┘                  ┌──────────────────────────────┐
               │  stdin: "stop"                  │  BridgeMain (app_process)    │
               │  stdout: BOOT / READY / ERR / F │  roda como shell (uid 2000)  │
               └────────────────────────────────▶│  - abre /system/bin/uinput   │
                                                 │  - cria o pad virtual        │
                                                 │  - lê o evdev do controle    │
                                                 └──────────────┬───────────────┘
                                                                ▼
                                                 ┌──────────────────────────────┐
   Controle real (ex.: GameSir X5 Lite) ────────▶│  /dev/uinput                 │
        (só no modo forwarding)                  │  Xbox One / DualShock 4      │
                                                 │  virtual                     │
                                                 └──────────────┬───────────────┘
                                                                ▼
                                                          Jogo (COD Mobile,
                                                          Moonlight, ...)
```

O truque em uma frase: o **Shizuku** roda um servidor como usuário `shell`
(**uid 2000**) — o mesmo nível de acesso do ADB, sem root. Com a permissão dele,
o app lança um **processo remoto** (`BridgeMain`, via `app_process` com o classpath
do próprio APK) nesse nível. É esse processo que abre o **`/system/bin/uinput`** e
cria o dispositivo virtual com identidade de **Xbox One** ou **DualShock 4** para o
Android inteiro enxergar.

O app e o processo remoto conversam por linhas de texto simples:

- **stdout do BridgeMain → app:** `BOOT` (subiu), `READY` (pad criado, bridge ativa),
  `ERR <msg>` (erro, com o motivo), `F <frames>` (contador de frames no forwarding).
- **stdin do app → BridgeMain:** `stop` encerra; fechar o stdin (EOF) também encerra.

### Os dois modos

| Modo | Forwarding | Como funciona | Quando usar |
|------|-----------|---------------|-------------|
| **Âncora** | **Desligado** | O app só cria o pad virtual. O jogo vê que existe um Xbox/DS4, liga o suporte a controle e lê o **seu controle real direto** — sem atraso extra. | **COD Mobile** e jogos que só precisam que o controle oficial "exista". |
| **Forwarding** | **Ligado** | Você escolhe o controle real na lista e o BridgeMain lê os botões/analógicos dele (evdev) e repassa tudo para o pad virtual. | **Moonlight** e jogos que só leem o dispositivo oficial. |

---

## 🔧 A história da correção (0.5.0)

Nas versões até a 0.4.x, o app usava o caminho clássico do Shizuku:
`bindUserService` para subir um `UserService` privilegiado. No aparelho do autor,
esse bind **nunca completava** — a tela ficava eternamente em *"Connecting to
Shizuku…"*. Os diagnósticos embutidos no app provaram onde estava o problema:

```
Diagnostics: ping=true perm=0 (0=granted) shizukuApi=13.5 uid=2000
svc=false attempts=2 peek=-1
```

Ou seja: o Shizuku estava **vivo** (`ping=true`), rodando como shell (`uid=2000`),
a permissão estava **concedida** (`perm=0`) — mas o processo do UserService
**nunca subia** (`svc=false`, `peek=-1`). Retry com timeout, matar o daemon travado,
tag nova, versão acima dos timestamps antigos (0.4 → 0.4.2): nada resolveu, porque o
handshake de attach do UserService morria em silêncio naquele aparelho.

A **0.5.0 trocou a arquitetura em vez de insistir no bind**: o app agora lança o
`BridgeMain` direto via **`IShizukuService.newProcess`** (a fachada `Shizuku` da API
13.1.5 não expõe `newProcess`, então a chamada vai pelo binder), pulando todo o
handshake do UserService. Bônus importante: se o processo falhar ao subir, o
**erro volta escrito no log dentro do app** em vez de um timeout mudo.

E para nunca mais depurar no escuro, o app ganhou:

- **Área de log** rolável e selecionável na tela, com botão **Copy log**;
- Botão **Run diagnostics (id + logcat)**: roda como shell `id`,
  `ls -l /dev/uinput /system/bin/uinput`, `getprop` (versão do Android, SDK, modelo)
  e um `logcat` filtrado (xboxspoof, Shizuku, UserService, app_process,
  AndroidRuntime, FATAL, uinput, BridgeMain). Dispara sozinho se a bridge morrer
  antes do `READY` ou se o watchdog de 8s estourar.

Resultado, confirmado pelo autor no aparelho dele: **funcionou** — COD Mobile no
modo âncora e Moonlight com forwarding. 🎮

---

## ✅ Requisitos

- **Android 11 ou mais novo** (a depuração sem fio permite iniciar o Shizuku sem PC).
- **[Shizuku](https://shizuku.rikka.app/) instalado e rodando** (via depuração sem
  fio / Wireless debugging). **Reinicie o Shizuku depois de cada reboot** do celular.
- Um controle que o Android já reconheça (o autor usa um **GameSir X5 Lite**).
- Recomendado: colocar **Shizuku e Gamepad Bridge com uso de bateria "Sem restrições"
  (Unrestricted)**, porque alguns fabricantes matam apps em segundo plano.

---

## ▶️ Como usar

1. Ative as **Opções do desenvolvedor** e a **Depuração sem fio**, abra o Shizuku e
   inicie ele. (Depois de reiniciar o celular, inicie o Shizuku de novo.)
2. Abra o **Gamepad Bridge** e toque em **Grant Shizuku permission**; aceite a
   permissão no Shizuku.
3. Escolha **Xbox One Controller** ou **Dualshock 4 Controller**.
4. Escolha o modo:
   - **Forwarding desligado (âncora)** — só cria o pad virtual; o jogo lê seu
     controle direto, sem atraso. **É o modo do COD Mobile.**
   - **Forwarding ligado** — toque em **Choose controller**, escolha seu controle
     na lista, e os inputs dele são repassados ao pad virtual.
     **É o modo que funcionou no Moonlight.**
5. Toque em **Start the bridging**. Em ~1 segundo o banner fica verde
   (**"BRIDGE IS RUNNING"**). Abra o jogo e jogue.
6. Para parar, toque em **Stop** no app (ou pare o Shizuku).

Se algo não subir, olhe o **log na parte de baixo da tela** — o motivo aparece ali.
O botão **Run diagnostics (id + logcat)** coleta o estado do Shizuku, do
`/dev/uinput` e do logcat para ajudar a depurar.

---

## 🔨 Como compilar

### Pelo GitHub Actions (sem Android Studio)

1. Faça push do repositório para o GitHub.
2. Abra a aba **Actions**. O workflow **Build APK** roda a cada push na `main`
   (ou toque em *Run workflow*).
3. Quando ficar verde, abra a execução e baixe **Gamepad-Bridge-APK** em
   *Artifacts* (é um zip com o APK dentro).
4. Para um download permanente, crie uma **Release** com tag começando com `v`
   (por exemplo `v0.5.0`); o workflow anexa o APK nela automaticamente.

Os builds são **debug-signed com uma chave nova a cada vez**, então
**desinstale o app antigo antes de instalar um build novo** se o Android recusar
por assinatura diferente.

### Pelo Android Studio

Abra a pasta do projeto no Android Studio e rode no seu celular, como qualquer
app Android (Kotlin, `compileSdk 34`, `minSdk 26`, dependências
`dev.rikka.shizuku:api/provider:13.1.5`).

### Companion web

```bash
npm install
npm run dev      # http://localhost:3000
npm run build
```

---

## ⚠️ Limitações conhecidas

- O mapeamento de botões/eixos é ajustado para controles que já reportam layout
  estilo Xbox (como o GameSir X5 Lite). Outros controles podem mapear errado;
  ainda não existe uma tela de "aperte um botão para mapear".
- No forwarding, o controle real **não é escondido** do jogo. Nos testes do autor
  isso não gerou input duplicado, mas outros jogos podem se comportar diferente.
  Esconder o controle real exigiria código nativo e não está implementado.
- D-pads reportados como botões (em vez de hat) e controles sem gatilhos
  analógicos não são tratados.
- O Shizuku precisa ser reiniciado depois de cada reboot do celular.
- Testado de verdade em um aparelho e um controle (o do autor). Outros
  aparelhos/fabricantes podem ter comportamentos diferentes — o log e o botão de
  diagnósticos existem justamente para isso.

---

## 🕘 Histórico de versões

| Versão | O que mudou |
|--------|-------------|
| **0.3** | Versão original: pad virtual Xbox One/DS4 via Shizuku `UserService` + `uinput`, modos âncora e forwarding. |
| **0.4 – 0.4.2** | Tentativas de consertar o bind do UserService: retry com timeout matando o daemon travado, `onBindingDied`/`onNullBinding`, botão Reconnect, tag/versão novas, diagnósticos na tela. O bind continuou nunca completando no aparelho do autor. |
| **0.5.0** | **Nova arquitetura**: sem `bindUserService` — processo remoto `BridgeMain` via Shizuku `newProcess` + `app_process`, erros visíveis no log do app, botão de diagnósticos (id + logcat). **Confirmada funcionando** pelo autor em 26/12/2026 (COD Mobile âncora, Moonlight forwarding). |

---

## 📄 Licença

MIT — veja o arquivo [`LICENSE`](LICENSE).

---

<p align="center"><sub>Gamepad Bridge — criado por <b>Kevin Christopher da Silva Veiga (KCVeiga)</b> 🎮</sub></p>
