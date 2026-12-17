# Sincronização na Nuvem do Kybio (Android + Windows Desktop)

> **Status:** Aprovado para planejamento e implementação. Substitui o rascunho não implementado [2026-12-07-folder-sync-design.md](2026-12-07-folder-sync-design.md).

## Intent & Why

Permitir que qualquer usuário do **Kybio** continue sua leitura de forma transparente entre **Kybio Android (`app/`)** e **Kybio Windows/Desktop (`desktopApp/`)** mantendo um save centralizado na própria nuvem do usuário, sem depender de servidor mantido pelo projeto, sem Google Play Services (compatível inclusive com a variante `foss`) e com suporte real a adições e remoções de progresso.

## Goals, Non-Goals & Anti-Goals

- **Goals:**
  - Sincronizar automaticamente biblioteca (favoritos, notas, flags de mangá, scanlators excluídos), categorias e associações, capítulos (lido, bookmark, última página lida), histórico (`readAt`, `readDuration`), vínculos de tracking, repositórios de extensões (`extensionStores`) e preferências compartilhadas leves (prioridade de idiomas e filtros de conteúdo +18).
  - Usar **Google Drive (`appDataFolder`)** via API REST (OkHttp puro + OAuth 2.0 PKCE) atrás de uma interface plugável `SyncStorage` (preparada para WebDAV/self-hosted no futuro).
  - Usar **3-way merge** (`base` local do último sync + estado `local` + estado `remote`) para propagar tanto adições quanto remoções (desfavoritar, desmarcar capítulo como lido, remover bookmark, excluir categoria, voltar página) sem exigir migrações de schema no SQLDelight.
  - Disparar sincronização de forma orientada a eventos (abrir/retomar app, sair do leitor, fechar janela no PC, debounce de ~30s após edições + botão manual), com fila offline (`dirty`) que sincroniza ao reconectar.
  - Garantir segurança dos dados: diálogo no primeiro sync quando ambos os lados têm dados, backup local `.tachibk` automático antes de operações destrutivas, controle de concorrência otimista no Drive e histórico das últimas 3–5 versões na nuvem para rollback.
  - Oferecer tela completa nos Ajustes (Android e Desktop) e indicador discreto fora dos Ajustes visível apenas durante sincronização ou erro (ex.: sessão expirada).
- **Non-Goals:**
  - Não sincronizar mangás baixados, imagens/CBZs locais, tema, layout de tela, configurações específicas do leitor por plataforma, cookies/Cloudflare ou tokens OAuth de trackers.
  - Não exigir servidor intermediário próprio na v1.
  - Não implementar criptografia ponta a ponta (E2EE) com senha na v1 (apenas reservar cabeçalho/flag no envelope versionado para suporte futuro).
  - Não instalar automaticamente APKs/JARs de extensões faltantes na v1 (fontes ausentes continuam representadas por `StubSource` + `extensionStores` sincronizados).
- **Anti-Goals:**
  - Nunca alterar `gradle/` sem solicitação explícita.
  - Nunca travar a abertura ou o fechamento da UI se a rede estiver lenta/indisponível ou a sessão expirada.
  - Nunca atualizar o snapshot `base` local antes de confirmar o upload na nuvem ou sobrescrever o banco local com um snapshot remoto corrompido/incompatível.

## Architecture

### 1. Módulo KMP compartilhado (`:core:sync`)

Compartilhado por `:app` (Android) e `:desktopApp` (JVM/Windows), usando as dependências já presentes no repositório (`kotlinx-serialization-protobuf`, `kotlinx-serialization-json`, `okio`, `okhttp`, `kotlinx-coroutines-core`, `kotlinx-datetime`, `metro`).

- **Formato do Envelope (`kybio-sync-v1`, extensão `.kbs`):**
  - Magic header + `schemaVersion = 1` + `encryptionMode = NONE (0)` (reservado para E2EE futuro) + payload ProtoBuf comprimido em Gzip.
  - Metadados no snapshot: `deviceId`, `createdAtEpochMs`, `appVersion`.
  - Conteúdo:
    - `categories`: identificadas por `name` (`order`, `flags`).
    - `mangas`: identificados por chave natural `(sourceId, url)` — contém `favorite`, `favoriteAt`, `title`, metadados básicos de fallback, `viewerFlags`, `chapterFlags`, `notes`, `categoryNames`, `excludedScanlators`, `chapters` (chave `url`: `read`, `bookmark`, `lastPageRead`, `name`, `chapterNumber`, `scanlator`, `sourceOrder`), `history` (chave `chapterUrl`: `readAtEpochMs`, `readDurationMs`) e `tracks` (chave `trackerId`: progresso/status/score/remoteId).
    - `sources`: mapa `sourceId -> name` para preservar `StubSource` quando a extensão ainda não está instalada.
    - `extensionStores`: identificados por `indexUrl`.
    - `sharedPreferences`: `hideHentai: Boolean`, `hideViolence: Boolean`, `languagePriority: List<String>`.

### 2. Algoritmo de 3-Way Merge (`ThreeWaySyncMerger`)

Entrada: `base: SyncSnapshot?`, `local: SyncSnapshot`, `remote: SyncSnapshot`.

- **Sem `base` (primeiro sync no modo `MERGE`):**
  - União aditiva determinística (favoritos = `local || remote`, `read = local || remote`, `bookmark = local || remote`, `lastPageRead = max`, `history.readAt = max`, categorias/repos/scanlators = união, preferências compartilhadas = remoto se local ainda estiver no valor padrão, caso contrário local).
- **Com `base` (sync contínuo):**
  - **Regra geral de 3 vias por entidade/campo:**
    - `local == base && remote == base` → inalterado.
    - `local != base && remote == base` → vence `local` (propaga adições, edições e **remoções** locais).
    - `local == base && remote != base` → vence `remote` (propaga adições, edições e **remoções** remotas).
    - `local != base && remote != base` (conflito simultâneo):
      - **Capítulos (`read`, `bookmark`, `lastPageRead`)**: vence o lado com `history.readAt` mais recente para aquele capítulo; em empate de timestamp, `read = local.read || remote.read`, `bookmark = local.bookmark || remote.bookmark`, `lastPageRead = max`.
      - **Histórico**: `readAt = max(local, remote)` e `readDuration = max(local, remote)` (se removido em um lado e lido novamente mais tarde no outro, vence a leitura mais recente).
      - **Mangá (`favorite`, `notes`, `viewerFlags`, `chapterFlags`, `categoryNames`, `excludedScanlators`)**: vence o snapshot com `createdAtEpochMs` mais recente (com `favoriteAt` preservando o mais antigo quando ambos favoritos).
      - **Categorias, `extensionStores`, `sharedPreferences`**: vence o snapshot com `createdAtEpochMs` mais recente.

### 3. Extração e Aplicação Transacional (`SyncRepository` / `SyncRepositoryImpl`)

- Diferente de `RestoreRepositoryImpl` (que é estritamente aditivo para restauração de `.tachibk`), `SyncRepositoryImpl` (em `:data`) lê e aplica o `SyncSnapshot` completo em uma única transação SQLDelight:
  - Atualiza `favoriteAt` (inclusive `null` para desfavoritar), `userRead`, `userBookmark`, `userLastPageRead` (inclusive voltando para `false` ou página menor quando decidido pelo 3-way merge), categorias (criando, renomeando ordem/flags e excluindo removidas), `manga_category`, `excluded_scanlator`, `extension_store`, `manga_track`, `history` e preferências compartilhadas (`hideHentaiPreference`, `hideViolencePreference`, `languagePriorityPreference`).
  - Nunca apaga capítulos ou mangás não relacionados que ainda estejam sendo baixados/navegados; apenas aplica o estado de usuário sincronizado.

### 4. Transporte Plugável (`SyncStorage`) e Google Drive (`appDataFolder`)

- Interface `SyncStorage`:
  - `fetchLatest(): RemoteSnapshot?` (retorna bytes + `revisionId` + `modifiedAtEpochMs`)
  - `uploadLatest(bytes: ByteArray, expectedRevisionId: String?): RemoteRevision` (lança `RemoteConflictException` se o remoto mudou)
  - `listHistory(): List<RemoteVersionInfo>`
  - `downloadVersion(versionId: String): ByteArray`
- `GoogleDriveSyncStorage`:
  - Escopo OAuth: `https://www.googleapis.com/auth/drive.appdata` + `https://www.googleapis.com/auth/userinfo.email` (apenas para exibir a conta conectada nos Ajustes).
  - Arquivo principal: `kybio-sync-latest.kbs` no espaço `appDataFolder`.
  - Concorrência otimista: verifica `headRevisionId`/`md5Checksum` (e `If-Match` / metadata check) antes e durante o update; em conflito lança `RemoteConflictException` para o `SyncCoordinator` rebaixar e refazer o 3-way merge (até 3 tentativas).
  - Histórico na nuvem: antes de sobrescrever `kybio-sync-latest.kbs` (quando houver mudança real), copia/cria snapshot datado `kybio-sync-history-<epochMs>.kbs` e mantém no máximo **4 versões históricas** (total até 5 versões contando com `latest`), apagando as excedentes mais antigas.

### 5. Autenticação OAuth 2.0 + PKCE (Sem Google Play Services)

- `GoogleOAuthClient` em `:core:sync` gerencia PKCE (`S256`), troca de código por tokens, refresh automático antes da expiração e tratamento de `invalid_grant` (sessão revogada/expirada → estado `AuthExpired`).
- **Android (`app/`)**:
  - Credenciais injetadas em `BuildConfig` via `local.properties` / variáveis de ambiente no CI (Android OAuth Client ID vinculado a `io.github.angabss.kybio` + SHA-1).
  - Abre navegador / Custom Tabs e recebe retorno via `GoogleSyncOAuthCallbackActivity` (deep link com scheme reverso do Client ID).
  - Tokens armazenados criptografados com `AndroidKeyStore` (AES/GCM/NoPadding) em `context.noBackupFilesDir`.
- **Desktop (`desktopApp/`)**:
  - Credenciais injetadas no build (Desktop OAuth Client ID + Client Secret via `local.properties` / CI secrets, com override por variáveis de ambiente em desenvolvimento).
  - Abre navegador padrão (`java.awt.Desktop.browse`) com servidor HTTP loopback temporário em `http://127.0.0.1:<porta livre>/callback` + PKCE.
  - Tokens armazenados em `DesktopPaths.syncDir` com permissões restritas ao usuário atual (`AclFileAttributeView` no Windows / `0600` em POSIX).

### 6. Orquestração, Primeiro Sync, Segurança e UI

- `SyncCoordinator`:
  - Serializado por `Mutex`, expõe `StateFlow<SyncUiState>`.
  - **Primeiro sync (sem `base` local):**
    - Local vazio & Remoto existe → aplica remoto direto.
    - Local existe & Remoto vazio → envia local direto.
    - Ambos têm dados → entra em `SyncUiState.NeedsFirstSyncChoice(localSummary, remoteSummary)` aguardando escolha do usuário: `MERGE` (padrão), `USE_REMOTE` ou `USE_LOCAL`.
  - **Backup local de segurança:** antes de aplicar `USE_REMOTE`, rollback de versão da nuvem ou um 3-way merge com mudanças destrutivas (desfavoritar/desmarcar/deletar categoria), gera um `.tachibk` em pasta dedicada de safety-backups (mantendo os últimos 3) via `BackupCreator`.
  - **Gravação atômica do `base`:** `base.kbs` é escrito em `base.kbs.tmp` e renomeado atomicamente **somente após** o upload no Drive retornar sucesso.
  - **Debounce & Offline:** `markLocalDirty()` agenda sync após **30 segundos** (reiniciando o timer a cada edição). Se offline ou erro transitório de rede, mantém `hasPendingLocalChanges = true` em `SyncPreferences` e sincroniza automaticamente quando a rede voltar ou o app retomar.
- **UI (Android e Desktop):**
  - **Ajustes:** seção/card **"Sincronização na Nuvem (Google Drive)"** com status da conta, último sync, botão **Sincronizar agora**, switch de sync automático, diálogo de primeiro sync, lista **Restaurar versão anterior da nuvem** (até 5 versões) e ações avançadas (**Forçar envio** / **Forçar download** com confirmação).
  - **Fora dos Ajustes:** indicador/badge discreto (`TopNavBar` no Desktop; barra/banner discreto no Android) exibido **apenas** quando `Syncing` (progresso sutil) ou `Error`/`AuthExpired` (toque abre a tela de Sync nos Ajustes).
