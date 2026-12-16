# Базовый официальный образ Jenkins LTS на базе Java 21
FROM jenkins/jenkins:lts-jdk21

# Переключаемся на root для установки Docker CLI (чтобы Jenkins мог управлять контейнерами на хосте)
USER root

# Устанавливаем необходимые утилиты, репозиторий Docker и пакеты docker-ce-cli + docker-compose-plugin
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates curl gnupg && \
    install -m 0755 -d /etc/apt/keyrings && \
    curl -fsSL https://download.docker.com/linux/debian/gpg | gpg --dearmor -o /etc/apt/keyrings/docker.gpg && \
    chmod a+r /etc/apt/keyrings/docker.gpg && \
    . /etc/os-release && \
    echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] https://download.docker.com/linux/debian $VERSION_CODENAME stable" > /etc/apt/sources.list.d/docker.list && \
    apt-get update && \
    apt-get install -y --no-install-recommends docker-ce-cli docker-compose-plugin docker-buildx-plugin && \
    rm -rf /var/lib/apt/lists/*

# Устанавливаем плагины Jenkins заранее (Pipeline, Git, JCasC, Job DSL), чтобы не качать на зачёте
RUN jenkins-plugin-cli --plugins \
    workflow-aggregator \
    git \
    configuration-as-code \
    job-dsl

# Разрешаем git работать с примонтированным локальным каталогом /workspace
RUN git config --global --add safe.directory '*'

# Отключаем мастер первоначальной настройки (Setup Wizard), разрешаем локальный git checkout (file:///workspace) и указываем путь к конфигу JCasC
ENV JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Dhudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT=true" \
    CASC_JENKINS_CONFIG=/usr/share/jenkins/ref/casc.yaml

# Копируем конфигурацию JCasC (вне /var/jenkins_home, чтобы не перекрывалось томом) и скрипт автозапуска
COPY casc.yaml /usr/share/jenkins/ref/casc.yaml
COPY trigger-on-startup.groovy /usr/share/jenkins/ref/init.groovy.d/trigger-on-startup.groovy
