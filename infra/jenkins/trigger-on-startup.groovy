import jenkins.model.Jenkins

// Автоматически запускает pipeline при каждом старте или перезапуске контейнера Jenkins
Thread.start {
    sleep(10000) // Даём JCasC 10 секунд, чтобы он успел создать job kickstarter-pipeline
    def instance = Jenkins.getInstanceOrNull()
    if (instance != null) {
        def job = instance.getItemByFullName('kickstarter-pipeline')
        if (job != null && !job.isBuilding() && !job.isInQueue()) {
            println("[init.groovy] Автозапуск kickstarter-pipeline после старта/перезапуска Jenkins...")
            job.scheduleBuild2(0)
        }
    }
}
