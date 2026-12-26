### Пример использования
```sh 
python gradle_cache.py \
  --url https://example.com/my-library-1.0.jar \
  --group com.example \
  --artifact my-library \
  --version 1.0
  --extension jar
  --classifier source
```
Результат:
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