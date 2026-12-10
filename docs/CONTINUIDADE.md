# Continuidade — Sereno

Guia curto para manter, recuperar e diagnosticar o app depois de uma queda.

## 1. Onde os dados ficam

| Dado | Arquivo | Recuperação |
|---|---|---|
| Diário | `filesDir/journal.json` + `journal.json.bak` | o app lê o `.bak` sozinho se o principal estiver ilegível |
| Misturas | `filesDir/mixes.json` + `mixes.json.bak` | mesma regra |
| Ajustes | `SharedPreferences` `sereno_prefs` | sem cópia automática |

O app é local por padrão. Existe sincronização/backup opcional na nuvem (Cloudflare Worker + D1 + R2), ativada pelo usuário nos Ajustes.

## 2. Como ver os arquivos no aparelho

```sh
adb shell run-as com.opencode.sereno ls -l files
adb shell run-as com.opencode.sereno cat files/journal.json > journal.json
adb shell run-as com.opencode.sereno cat files/mixes.json > mixes.json
```

Para devolver um arquivo corrigido:

```sh
adb push journal.json /data/local/tmp/journal.json
adb shell run-as com.opencode.sereno cp /data/local/tmp/journal.json files/journal.json
```

Feche o app antes de copiar. Abra de novo depois.

## 3. Logs

O app usa as tags `SerenoStorage`, `SerenoJournal`, `SerenoMixes`,
`SerenoPlayer`, `SerenoMain` e `SerenoReminder`.

```sh
adb logcat -s SerenoStorage SerenoJournal SerenoMixes SerenoPlayer SerenoReminder
```

Falhas que antes eram silenciosas agora aparecem nessas tags: gravação em disco,
leitura de JSON, início e fim do serviço de reprodução, wakelock e reagendamento
do lembrete.

## 4. Compilar e instalar (WSL)

```sh
MSYS2_ARG_CONV_EXCL='*' wsl.exe -d Ubuntu bash -lc \
  'export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64; \
   export ANDROID_HOME=$HOME/android-sdk; \
   cd /mnt/c/Scripts/Android/Sereno && \
   bash ./gradlew compileDebugKotlin lintDebug assembleDebug'
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Use `bash ./gradlew ... > /tmp/build.log 2>&1; echo EXIT=$?` para conferir o
código de saída. `tail` esconde erros quando usado sozinho.

## 5. Lembrete diário

- Horário: 20h local, com `setAndAllowWhileIdle`.
- `ReminderReceiver` mostra a notificação e reagenda para o dia seguinte.
- `BootReceiver` reagenda depois do reinício, se o lembrete estiver ligado.
- Permissão necessária: `RECEIVE_BOOT_COMPLETED`.
- Se a notificação não aparecer, confira a permissão de notificações do app.

## 6. Reprodução de áudio

- `PlaybackService` e `MeditationService` são foreground services de mídia.
- O `Player` mantém um wakelock por até 12 horas enquanto toca.
- Se o app for encerrado pelo sistema, a sessão para. Abra o app e toque de novo.
- Em queda de áudio, confira `SerenoPlayer` no logcat.

## 7. Publicar a demonstração

O arquivo `index.html` é autocontido. O workflow `.github/workflows/pages.yml`
publica a página no GitHub Pages a cada `push` na `main`.

- URL: <https://vitortsouza.github.io/Sereno/>
- Para publicar de novo: Actions → "Publicar demonstração" → Run workflow.
- Se a página não abrir, verifique Settings → Pages → Source = GitHub Actions.

## 7. Sincronização na nuvem

- Endpoint: `https://sereno-sync.sky-rel-9ae.workers.dev`
- Código: `sync-api/` (Worker single-file, D1 `sereno-db`, R2 `sereno-backups`).
- Cliente Android: `app/src/main/java/com/opencode/sereno/sync/SyncManager.kt`.
- Credenciais: conta por email/senha; token JWT guardado em SharedPreferences `sereno_sync` (não versionado).
- Tombstones de exclusão em `filesDir/sync_tombstones.json`.
- Para reimplantar o Worker: `cd sync-api && wrangler deploy` (requer token com Workers Scripts:Edit, D1:Edit, R2:Edit).
- O segredo `JWT_SECRET` está no Worker; não está no repositório.

## 8. Checklist antes de cada release

1. `compileDebugKotlin` sem erro.
2. `lintDebug` sem erro.
3. `assembleDebug` gera o APK.
4. Instalar com `adb install -r` e abrir o app.
5. Testar: tocar um som, salvar mistura, escrever no diário, respirar, meditar.
6. Subir `versionCode` e `versionName` em `app/build.gradle`.
7. Registrar o que não foi possível testar na nota da release.
