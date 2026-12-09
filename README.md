# Sereno

[![Demonstração](https://img.shields.io/badge/demonstra%C3%A7%C3%A3o-abrir%20no%20navegador-9fe3cf)](https://vitortsouza.github.io/Sereno/)

**Demonstração interativa:** <https://vitortsouza.github.io/Sereno/>

A página acima mostra as abas principais do app com conteúdo de exemplo. Dá para
tocar nos sons, montar uma mistura, respirar, meditar e escrever no diário. Ela é
publicada pelo GitHub Actions a cada `push` na branch `main`
(`.github/workflows/pages.yml`) e não fala com nenhum servidor.

Aplicativo Android pessoal para desacelerar com sons reais, respiração guiada,
meditação, diário de gratidão e rotinas de sono. Funciona offline e não exige
conta, cadastro ou servidor.

## Estado atual

- Versão: `0.7.0` (`versionCode 8`)
- Pacote: `com.opencode.sereno`
- Android mínimo: 8.0 (API 26)
- Alvo: Android 15 (API 35)
- Build validado no dispositivo: build 30

## Recursos

- Biblioteca com 31 gravações reais de natureza, música e ambientes.
- Mixer de até três camadas, misturas salvas, favoritos e busca.
- Timer com fade, modo dormir, notificação e controles por Bluetooth/fone.
- Respiração guiada com padrões, vibração, som guia e narração opcional.
- Meditação com voz offline do Brasil, ritmo ajustável, ambiente e tela bloqueada.
- Diário de gratidão com humor, histórico, exportação e lembrete diário.
- Tema claro, escuro ou do sistema.

## Requisitos para compilar

- Android Studio recente ou JDK 17.
- Android SDK 35.
- Conexão com a internet na primeira compilação para baixar dependências.

O projeto inclui Gradle Wrapper 8.7. No Linux/macOS, torne o script executável:

```sh
chmod +x gradlew
```

## Como compilar

Linux/macOS:

```sh
./gradlew :app:assembleDebug
```

Windows (pelo WSL, com o SDK do Linux):

```sh
MSYS2_ARG_CONV_EXCL='*' wsl.exe -d Ubuntu bash -lc \
  'export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64; \
   export ANDROID_HOME=$HOME/android-sdk; \
   cd /mnt/c/Scripts/Android/Sereno && bash ./gradlew compileDebugKotlin'
```

Windows (com o SDK no Windows):

```bat
gradlew.bat :app:assembleDebug
```

O APK de debug será gerado em:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Estrutura

```text
app/src/main/java/com/opencode/sereno/
  audio/       síntese, catálogo e reprodução dos sons
  data/        preferências, diário, misturas e gravação em disco
  playback/    player, meditação, serviço e foco de áudio
  reminder/    agendamento, notificação e reagendamento após reinício
  ui/          telas, componentes e tema Compose
  util/        formatação de tempo compartilhada
app/src/main/assets/sounds/    gravações PCM
index.html                     demonstração interativa
docs/CONTINUIDADE.md           como manter, recuperar e diagnosticar
```

## Dados no aparelho

O diário (`journal.json`) e as misturas (`mixes.json`) ficam em `filesDir`.
A gravação é atômica: escreve em arquivo temporário, sincroniza com o disco e
troca o original, guardando a versão anterior em `.bak`. A escrita acontece em
uma thread própria, fora da interface. Se o JSON principal ficar ilegível, o app
tenta o `.bak` e registra o erro no logcat.

## Privacidade

Os dados ficam apenas no aparelho. Não há analytics, anúncios, login nem
requisições de rede em tempo de execução.

## Áudio e licenciamento

As gravações em `app/src/main/assets/sounds/` foram incluídas para uso pessoal
neste projeto. Antes de publicar o repositório como público, confirme os direitos
de redistribuição ou substitua/remova esses arquivos. Para manter o repositório
leve e evitar problemas de licença, uma opção é publicá-lo como privado.

## Pendências conhecidas

- Validar o lembrete diário após as 20h e após reiniciar o aparelho.
- Acessibilidade e ajustes para telas pequenas estão fora do escopo atual.
- Sincronização entre aparelhos ainda não existe.

## Roadmap

Consulte `ROADMAP.md` para o histórico das fases e pendências.
Consulte `docs/CONTINUIDADE.md` para o passo a passo de manutenção e recuperação.
