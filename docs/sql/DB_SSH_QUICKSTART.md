입시 홍보영상 포털 공용 DB 설치 및 접속
팀원 3명 기준 · 서버 관리자는 1·3·4·7단계, 팀원 전원은 2·5·8단계, 백엔드 담당자 한 명은 6단계를 추가로 진행한다.

서버에 PostgreSQL을 한 번 설치하고, 각자 Windows PC에서 SSH 터널을 열어 같은 shortsapi DB에 접속한다.
1. 서버 준비 · 관리자
1. 학교 또는 클라우드에서 Ubuntu Server 24.04 LTS x86-64 서버 한 대를 준비한다. ISO로 설치하면 live-server-amd64.iso를 선택한다.
2. 서버 콘솔에 sudo 권한이 있는 관리자 계정으로 로그인한다.
3. 서버 방화벽과 클라우드 보안 그룹에서 팀원이 사용할 VPN 대역 또는 승인된 IP의 TCP 22 접속을 허용한다. DB 포트 5432는 서버 내부에서만 사용한다.
4. Ubuntu 터미널에서 OpenSSH Server 9.6p1 계열과 PostgreSQL 16의 Ubuntu 제공 업데이트 버전을 설치한다.
sudo apt update
sudo apt install -y openssh-server postgresql-16 postgresql-client-16
sudo systemctl enable --now ssh.service postgresql.service
pg_lsclusters
sudo ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
5. 16 / main / 5432 / online을 확인한다. 팀원에게 서버 주소, SSH 포트(내부 22 또는 관리자가 지정한 포트포워딩 포트), 마지막 줄의 SHA256 지문, 각자 사용할 계정명을 전달한다. 세 명에게 shorts01, shorts02, shorts03을 하나씩 배정한다.
2. PC 프로그램 설치와 SSH 키 만들기 · 전원
1. Windows 11에서 시작 메뉴 → Windows PowerShell → 관리자 권한으로 실행을 누른다. 아래 명령으로 Windows 기본 OpenSSH Client를 설치한다.
Add-WindowsCapability -Online -Name OpenSSH.Client~~~~0.0.1.0
2. DBeaver Community 26.3.0에서 dbeaver-ce-26.3.0-windows-x86_64.exe를 다운로드한다. 설치 파일을 실행하고 기본 옵션으로 Next → Install → Finish를 누른다.
3. 관리자 창을 닫고 일반 Windows PowerShell을 새로 연다. 아래 명령을 실행하고 개인키 암호를 두 번 입력한다.
$Key = Join-Path $HOME '.ssh\shorts_db'
New-Item -ItemType Directory -Force -Path (Split-Path $Key) | Out-Null
if (-not (Test-Path -LiteralPath $Key)) {
    ssh-keygen.exe -t ed25519 -a 64 -f $Key -C "shorts-$env:USERNAME"
}
4. 아래 한 줄로 공개키를 복사하고 본인의 계정명과 함께 관리자에게 전달한다. 확장자가 없는 shorts_db 개인키는 본인 PC에 보관한다.
(Get-Content -LiteralPath "$HOME\.ssh\shorts_db.pub" -Raw).Trim() | Set-Clipboard
3. 팀원 SSH 계정과 공개키 등록 · 관리자
새 Ubuntu 서버의 관리자 터미널에서 한 번 실행한다. shorts01부터 차례대로 입력 안내가 나오면 해당 팀원이 보내 준 ssh-ed25519로 시작하는 공개키 한 줄을 붙여넣고 Enter를 누른다.
(
    set -eu
    sudo -v
    for u in shorts01 shorts02 shorts03; do
        read -r -p "$u 공개키 붙여넣기: " pub
        printf '%s\n' "$pub" | ssh-keygen -lf -
        sudo adduser --disabled-password --gecos "" --shell /usr/sbin/nologin "$u"
        dir="/home/$u/.ssh"
        sudo install -d -m 700 -o "$u" -g "$(id -gn "$u")" "$dir"
        printf '%s\n' "$pub" | sudo tee "$dir/authorized_keys" >/dev/null
        sudo chown "$u:$(id -gn "$u")" "$dir/authorized_keys"
        sudo chmod 600 "$dir/authorized_keys"
    done
)
같은 창에서 세 계정이 서버의 PostgreSQL로만 터널을 열도록 설정한다.
(
    set -eu
    cfg=/etc/ssh/sshd_config.d/60-shorts-db.conf
    sudo test ! -e "$cfg"
    sudo tee "$cfg" >/dev/null <<'SSHCONF'
Match User shorts01,shorts02,shorts03
    AuthenticationMethods publickey
    AllowTcpForwarding local
    AllowStreamLocalForwarding no
    PermitOpen 127.0.0.1:5432
    MaxSessions 0
    PermitTTY no
    AllowAgentForwarding no
    X11Forwarding no
Match all
SSHCONF
    sudo sshd -t
    sudo systemctl reload ssh.service
)
4. 공용 DB와 비밀번호 생성 · 관리자
Ubuntu 터미널에서 아래 블록을 한 번 실행한다. 빈 DB와 백엔드 계정, 팀원별 조회 계정이 만들어진다.
sudo -u postgres psql -X -v ON_ERROR_STOP=1 -p 5432 -d postgres <<'SQL'
CREATE ROLE shorts_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE shorts_read NOLOGIN;
CREATE ROLE shorts01 LOGIN IN ROLE shorts_read;
CREATE ROLE shorts02 LOGIN IN ROLE shorts_read;
CREATE ROLE shorts03 LOGIN IN ROLE shorts_read;
CREATE DATABASE shortsapi OWNER shorts_app ENCODING 'UTF8' TEMPLATE template0;
REVOKE CONNECT, TEMPORARY ON DATABASE shortsapi FROM PUBLIC;
GRANT CONNECT ON DATABASE shortsapi TO shorts_read;
\connect shortsapi
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO shorts_app;
GRANT USAGE ON SCHEMA public TO shorts_read;
SQL
아래 블록을 실행한다. shorts_app → shorts01 → shorts02 → shorts03 순서로 각 계정에 서로 다른 DB 비밀번호를 두 번씩 입력한다.
for role in shorts_app shorts01 shorts02 shorts03; do
    echo "$role 비밀번호 설정"
    sudo -u postgres psql -X -p 5432 -d postgres -c "\\password $role"
done
팀원에게는 본인 계정의 DB 비밀번호를 개별 전달한다. shorts_app 비밀번호는 백엔드 담당자에게만 전달한다. 비밀번호와 개인키는 GitHub에 올리지 않는다.
5. SSH 터널 열기 · 전원
교외에서 학교 VPN이 필요한 경우 먼저 VPN에 연결한다. Windows PowerShell 창 A를 열고 아래 블록을 처음 한 번만 실행한다. 서버 주소에는 https:// 없이 주소만 입력한다.
& {
    $Server = (Read-Host '관리자에게 받은 서버 주소 (예: db.example.kr 또는 내부 IP)').Trim()
    $PortInput = (Read-Host '관리자에게 받은 SSH 포트 (기본 22)').Trim()
    $Port = if ($PortInput) { $PortInput } else { '22' }
    $UserName = (Read-Host '본인 계정명 (예: shorts02)').Trim()
    $SshConfig = Join-Path $HOME '.ssh\shorts_db.conf'
    if ($Server -notmatch '^[a-zA-Z0-9][a-zA-Z0-9.-]*$') { return }
    if ($Port -notmatch '^\d{1,5}$') { return }
    if ($UserName -cnotmatch '^shorts0[123]$') { return }
@"
Host shorts-db
    HostName $Server
    User $UserName
    Port $Port
    IdentityFile ~/.ssh/shorts_db
    IdentitiesOnly yes
    HostKeyAlgorithms ssh-ed25519
    LocalForward 127.0.0.1:15432 127.0.0.1:5432
    ExitOnForwardFailure yes
    ServerAliveInterval 30
"@ | Set-Content -LiteralPath $SshConfig -Encoding Ascii
}
같은 창에서 아래 명령을 실행한다.
ssh.exe -F "$HOME\.ssh\shorts_db.conf" -N -T shorts-db
관리자가 알려 준 서버 지문과 일치하면 yes를 입력하고 2단계에서 만든 개인키 암호를 입력한다. 커서만 깜박이는 상태로 창 A를 최소화한다. 터널은 이 창을 열어 둔 동안 유지된다.
6. 백엔드에서 테이블 생성 · 백엔드 담당자 한 명
1. Microsoft OpenJDK 21 LTS에서 Windows x64 MSI를 설치한다. PATH와 JAVA_HOME 설정을 선택한다.
2. 백엔드 저장소의 `main` 브랜치를 `git clone` / `git pull` 받거나 Code → Download ZIP으로 압축을 푼다.
3. `src/main/resources/db/migration`에 `V1__init.sql` ~ `V10__duration_5sec_steps_and_preset_defaults.sql` (`V8` `request_scenes` 뷰 · `plan_snapshot_json` · 화자별 `cues_json`, `V9` `scenario_presets`, `V10` 5초 단위 길이 확장·프리셋 사진 분리 포함) 파일 10개가 모두 있는지 확인한다. 빈 DB에 테이블은 Flyway가 자동 생성하므로 SQL을 따로 실행하지 않는다. *(이 DB로 사이트 로그인까지 해야 한다면 첫 실행 때만 `APP_SEED_ENABLED=true`와 `APP_SEED_PASSWORD=<새 비밀번호>` (`cnsu2027!` 금지)를 함께 지정한다.)*
4. gradlew.bat과 build.gradle이 있는 폴더를 연다. 파일 탐색기 주소창에 powershell을 입력하고 Enter를 눌러 창 B를 연다.
5. 아래 블록을 실행한다. 비밀번호 입력란에는 shorts_app의 DB 비밀번호를 입력한다.
& {
    $env:DB_URL = 'jdbc:postgresql://127.0.0.1:15432/shortsapi'
    $env:DB_USERNAME = 'shorts_app'
    $env:SERVER_ADDRESS = '127.0.0.1'
    $env:PORT = '8080'
    $env:APP_AI_MODE = 'stub'
    $env:APP_LLM_MODE = 'stub'
    $env:APP_SEED_ENABLED = 'false'
    $env:APP_SCHEDULER_ENABLED = 'false'
    $env:SPRING_FLYWAY_ENABLED = 'true'
    $env:SPRING_FLYWAY_BASELINEONMIGRATE = 'false'
    $Secret = Read-Host 'shorts_app DB 비밀번호' -AsSecureString
    try {
        $env:DB_PASSWORD = [System.Net.NetworkCredential]::new('', $Secret).Password
        .\gradlew.bat --no-daemon bootRun
    } finally {
        Remove-Item Env:DB_PASSWORD -ErrorAction SilentlyContinue
        $Secret.Dispose()
    }
}
6. 창 B에서 Started ShortsapiApplication이 보이면 백엔드 상태 확인을 열어 UP을 확인하고 관리자에게 알린다. 이 설정은 DB 연결용이며 유료 영상 생성과 자동 작업은 꺼져 있다.
7. 팀원에게 영상 테이블 조회 권한 부여 · 관리자
6단계가 끝나면 Ubuntu 터미널에서 아래 블록을 한 번 실행한다.
sudo -u postgres psql -X -v ON_ERROR_STOP=1 -p 5432 -d shortsapi <<'SQL'
GRANT SELECT ON TABLE public.request_scenes, public.video_versions, public.job_cut_tasks TO shorts_read;
SELECT version, success FROM public.flyway_schema_history ORDER BY installed_rank;
SQL
버전 1~10의 success가 모두 t이면 팀원에게 접속 준비가 끝났다고 알린다.
8. DBeaver로 공용 DB 열기 · 전원
1. DBeaver → Database → New Database Connection → PostgreSQL → Next를 누른다.
2. Main 탭에 아래 값을 입력한다.
입력 항목	입력값
Host	127.0.0.1
Port	15432
Database	shortsapi
Username	본인 계정명. 예를 들어 shorts02
Password	관리자가 전달한 본인의 DB 비밀번호
SSH 터널 옵션	사용 안 함. PowerShell 창 A에서 이미 연결함


3. Test Connection을 누른다. 드라이버 창에서 Download를 누르고 연결 확인 후 Finish를 누른다.
4. 왼쪽에서 새 연결을 우클릭하고 SQL Editor → New SQL Script를 연다. 아래 쿼리를 붙여넣고 Ctrl + Enter를 누른다.
SELECT current_database() AS db_name,
       current_user AS db_user,
       COUNT(*) AS video_count
FROM public.video_versions;
shortsapi, 본인 계정명, 저장된 영상 버전 수가 나오면 완료다. 새 DB라면 영상 버전 수는 0이다. 팀원은 장면·영상 버전·클립 작업을 조회하고, 데이터 등록과 수정은 백엔드에서 진행한다.
다음 접속부터
1. Windows PowerShell에서 아래 한 줄을 실행하고 개인키 암호를 입력한다.
ssh.exe -F "$HOME\.ssh\shorts_db.conf" -N -T shorts-db
2. 창을 최소화하고 DBeaver에 저장한 연결을 더블클릭한다. 백엔드 실행이 필요하면 담당자만 6단계의 실행 명령을 다시 사용한다.
3. 작업이 끝나면 DBeaver 연결을 종료하고 실행 중인 백엔드 창과 SSH 창에서 차례로 Ctrl + C를 누른다.
