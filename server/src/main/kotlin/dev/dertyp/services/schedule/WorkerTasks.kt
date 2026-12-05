package dev.dertyp.services.schedule

import dev.dertyp.data.TaskConfiguration
import io.github.classgraph.ClassGraph

object WorkerTasks {
    val workerClasses: List<Class<out Worker>> by lazy {
        ClassGraph()
            .enableClasspath()
            .enableClassInfo()
            .enableAnnotationInfo()
            .acceptPackages("dev.dertyp.services.schedule")
            .scan().use { scanResult ->
                scanResult.getClassesWithAnnotation(WorkerTask::class.java.name)
                    .map { Class.forName(it.name, false, Worker::class.java.classLoader).asSubclass(Worker::class.java) }
                    .sortedBy { it.getAnnotation(WorkerTask::class.java).key }
            }
    }

    val byKey: Map<String, WorkerTask> by lazy {
        workerClasses.map { it.getAnnotation(WorkerTask::class.java) }.associateBy { it.key }
    }

    val defaults: List<TaskConfiguration> by lazy {
        workerClasses.map { it.getAnnotation(WorkerTask::class.java).defaultConfiguration() }
    }
}
