Эта утилита станет бесполезной после добавления в gradle возможности докачивания зависимостей после обрыва соединения https://github.com/gradle/gradle/issues/2598

### Пример использования
```sh 
java \
  -Durl='https://example.com/my-library-1.0.jar' \
  -Dthreads=4 \
  -Dmax_retries=10 \
  -Dchecksum_algorithm='SHA-256' \
  -Dexpected_checksum=e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 \
   ResumableDownloader.java
```
Обязательный параметр только *url*
```sh 
java \
  -Durl='https://cache-redirector.jetbrains.com/www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea/idea/2026.2.3/idea-2026.2.3.zip' \
   ResumableDownloader.java
```
Результат: group, artifact и version будут прочитаны из pom-файла
```
~/.gradle/manual-maven-repo/
└── com/
    └── example/
        └── my-library/
            └── 1.0/
                ├── my-library-1.0.jar
                └── my-library-1.0.pom
```
### Подключение в Gradle
В build.gradle:
```groovy
repositories {
    maven {
        url = uri("${gradle.gradleUserHomeDir}/manual-maven-repo")
    }
    mavenCentral()
}

dependencies {
    implementation 'com.example:my-library:1.0'
}
```
### Использование без интернета
После первого успешного разрешения зависимости Gradle сохранит её в собственном кэше.

В дальнейшем можно запускать:
```
./gradlew build --offline
```
Важно: это решение не подменяет внутреннюю структуру modules-2 вручную. Gradle самостоятельно заполнит свой настоящий кэш при разрешении зависимости из локального Maven-репозитория. Это значительно надёжнее прямой модификации внутреннего кэша Gradle.