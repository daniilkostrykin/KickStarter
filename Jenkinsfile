// Декларативный Pipeline Jenkins для локальной сборки и обновления микросервисов KickStarter (без вебхуков)
pipeline {
    // Запускаем сборку на любом доступном узле (в нашем случае — внутри контейнера Jenkins)
    agent any

    // Включаем BuildKit для поддержки RUN --mount=type=cache в наших Dockerfile
    environment {
        DOCKER_BUILDKIT = '1'
        COMPOSE_DOCKER_CLI_BUILD = '1'
    }

    // Триггеры запуска без вебхуков: опрос локального Git-репозитория каждые 2 минуты
    // (а автозапуск при перезапуске контейнера выполняет init.groovy.d/trigger-on-startup.groovy)
    triggers {
        pollSCM('H/2 * * * *')
    }

    // Глобальные параметры и защита от зависания сборки
    options {
        disableConcurrentBuilds() // Не запускать две сборки одновременно
        timeout(time: 15, unit: 'MINUTES') // Прервать сборку, если она зависла дольше 15 минут
        buildDiscarder(logRotator(numToKeepStr: '10')) // Хранить историю только последних 10 сборок
    }

    // Последовательность этапов CI/CD
    stages {
        stage('Checkout & Info') {
            steps {
                // Показываем текущий коммит и ветку из локального Git-репозитория
                sh '''
                    echo "=== Текущий коммит ==="
                    git log -n 1 --oneline
                    echo "=== Проверка Docker CLI ==="
                    docker version --format 'Client: {{.Client.Version}}, Server: {{.Server.Version}}'
                '''
            }
        }

        stage('Build Microservices (Docker)') {
            steps {
                // Пересобираем 6 микросервисов из /workspace (контекст сборки передаётся с файловой системы контейнера Jenkins в Docker-демон через docker.sock)
                sh '''
                    docker compose \
                      --project-name kickstarter \
                      --project-directory /workspace \
                      -f /workspace/docker-compose.yml \
                      build \
                      kickstarter-rest \
                      kickstarter-gateway \
                      kickstarter-audit-service \
                      kickstarter-grpc-server \
                      kickstarter-enrichment-client \
                      kickstarter-notification-service
                '''
            }
        }

        stage('Deploy & Restart Services') {
            steps {
                // Перезапускаем обновлённые микросервисы с новыми образами (--no-deps не трогает БД, Grafana и сам Jenkins)
                sh '''
                    docker compose \
                      --project-name kickstarter \
                      --project-directory /workspace \
                      -f /workspace/docker-compose.yml \
                      up -d --no-deps \
                      kickstarter-grpc-server \
                      kickstarter-rest \
                      kickstarter-audit-service \
                      kickstarter-enrichment-client \
                      kickstarter-notification-service \
                      kickstarter-gateway
                '''
            }
        }

        stage('Smoke Healthcheck') {
            steps {
                // Ждём и проверяем, что ключевые сервисы и Grafana отвечают HTTP 200
                sh '''
                    echo "Ожидаем готовность сервисов..."
                    for i in $(seq 1 30); do
                        if curl -sf http://kickstarter-gateway:9088/actuator/health >/dev/null && \
                           curl -sf http://kickstarter-rest:9080/actuator/health >/dev/null && \
                           curl -sf http://kickstarter-grafana:3000/api/health >/dev/null; then
                            echo "Все ключевые сервисы и Grafana здоровы!"
                            exit 0
                        fi
                        sleep 3
                    done
                    echo "Таймаут ожидания healthcheck!"
                    exit 1
                '''
            }
        }
    }

    // Действия, выполняемые после завершения этапов
    post {
        success {
            echo 'Pipeline успешно завершён: все микросервисы пересобраны и запущены!'
        }
        failure {
            echo 'Ошибка в pipeline! Проверьте логи этапа выше или docker logs.'
        }
    }
}
