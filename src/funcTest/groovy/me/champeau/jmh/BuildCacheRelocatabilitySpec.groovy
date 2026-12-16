/*
 * Copyright 2014-2021 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package me.champeau.jmh

import spock.lang.Unroll

import java.util.jar.JarFile

import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE

@Unroll
class BuildCacheRelocatabilitySpec extends AbstractFuncSpec {

    private File currentProjectDir

    @Override
    File getProjectDir() {
        currentProjectDir ?: super.projectDir
    }

    private void setupProject(File dir, File buildCacheDir, boolean includeTests) {
        currentProjectDir = dir
        dir.mkdirs()
        if (includeTests) {
            usingSample('java-project-with-test-dependencies')
        } else {
            usingSample('java-project')
        }

        def mainHelper = file('src/main/java/me/champeau/gradle/jmh/MainHelper.java')
        mainHelper.parentFile.mkdirs()
        mainHelper.text = '''
            package me.champeau.gradle.jmh;

            public class MainHelper {
                public static double compute(double x) {
                    return Math.sqrt(x);
                }
            }
        '''.stripIndent()

        def mainResource = file('src/main/resources/main-marker.txt')
        mainResource.parentFile.mkdirs()
        mainResource.text = 'main-v1\n'

        if (includeTests) {
            def testResource = file('src/test/resources/test-marker.txt')
            testResource.parentFile.mkdirs()
            testResource.text = 'test-v1\n'
        }

        if (buildCacheDir != null) {
            settingsFile << """

                buildCache {
                    local {
                        directory = new File(URI.create('${buildCacheDir.toURI()}'))
                    }
                }
            """.stripIndent()
        }

        buildFile << """

            jmh {
                includeTests = ${includeTests}
            }

            tasks.named('jmhJar') {
                outputs.cacheIf('Enable caching for relocatability test') { true }
            }
        """.stripIndent()
    }

    def "jmhJar is relocatable across different project directories (includeTests=#includeTests, #gradleVersion)"() {
        given:
        usingGradleVersion(gradleVersion)
        def buildCacheDir = new File(temporaryFolder, 'build-cache')
        def projectDirA = new File(temporaryFolder, 'checkout-a')
        def projectDirB = new File(temporaryFolder, 'nested/checkout-b')

        setupProject(projectDirA, buildCacheDir, includeTests)
        setupProject(projectDirB, buildCacheDir, includeTests)

        when:
        currentProjectDir = projectDirA
        def firstResult = build('jmhJar', '--build-cache')

        then:
        firstResult.task(':compileJava').outcome == SUCCESS
        firstResult.task(':compileJmhJava').outcome == SUCCESS
        includeTests ? firstResult.task(':compileTestJava').outcome == SUCCESS : firstResult.task(':compileTestJava') == null
        firstResult.task(':jmhRunBytecodeGenerator').outcome == SUCCESS
        firstResult.task(':jmhCompileGeneratedClasses').outcome == SUCCESS
        firstResult.task(':jmhJar').outcome == SUCCESS

        when:
        currentProjectDir = projectDirB
        def secondResult = build('jmhJar', '--build-cache')

        then:
        secondResult.task(':jmhRunBytecodeGenerator').outcome == FROM_CACHE
        secondResult.task(':jmhCompileGeneratedClasses').outcome == FROM_CACHE
        secondResult.task(':jmhJar').outcome == FROM_CACHE

        and:
        def jarName = includeTests ? 'java-project-with-test-dependencies-jmh.jar' : 'java-project-jmh.jar'
        def cachedJar = file("build/libs/${jarName}")
        cachedJar.exists()
        def entries = new JarFile(cachedJar).withCloseable { jar ->
            jar.entries().toList().collect { it.name } as Set
        }
        entries.contains('me/champeau/gradle/jmh/MainHelper.class')
        entries.contains('main-marker.txt')
        entries.contains('META-INF/BenchmarkList')
        !includeTests || entries.contains('me/champeau/jmh/HelperClassFromTestPackage.class')
        !includeTests || entries.contains('test-marker.txt')

        where:
        [includeTests, gradleVersion] << [
                [true, false],
                TESTED_GRADLE_VERSIONS
        ].combinations()
    }

    def "jmhJar rebuilds when source set outputs change"() {
        given:
        def projectDirA = new File(temporaryFolder, 'checkout-a')
        setupProject(projectDirA, null, true)

        when:
        currentProjectDir = projectDirA
        def firstResult = build('jmhJar')

        then:
        firstResult.task(':jmhJar').outcome == SUCCESS

        when:
        def upToDateResult = build('jmhJar')

        then:
        upToDateResult.task(':jmhJar').outcome == UP_TO_DATE

        when:
        file('src/main/java/me/champeau/gradle/jmh/MainHelper.java').text = '''
            package me.champeau.gradle.jmh;

            public class MainHelper {
                public static double compute(double x) {
                    return Math.sqrt(x) + 1.0;
                }
            }
        '''.stripIndent()
        def mainChangedResult = build('jmhJar')

        then:
        mainChangedResult.task(':jmhJar').outcome == SUCCESS

        when:
        def testHelper = file('src/test/java/me/champeau/gradle/jmh/HelperClassFromTestPackage.java')
        testHelper.text = testHelper.text.replace('return ', 'return 0.0 + ')
        def testChangedResult = build('jmhJar')

        then:
        testChangedResult.task(':jmhJar').outcome == SUCCESS

        when:
        file('src/main/resources/main-marker.txt').text = 'main-v2\n'
        def mainResourceChangedResult = build('jmhJar')

        then:
        mainResourceChangedResult.task(':jmhJar').outcome == SUCCESS

        when:
        file('src/test/resources/test-marker.txt').text = 'test-v2\n'
        def testResourceChangedResult = build('jmhJar')

        then:
        testResourceChangedResult.task(':jmhJar').outcome == SUCCESS

        when:
        def jmhBench = file('src/jmh/java/me/champeau/gradle/jmh/JavaBenchmarkThatDependsOnTest.java')
        jmhBench.text = jmhBench.text.replace('2.5', '3.5')
        def jmhChangedResult = build('jmhJar')

        then:
        jmhChangedResult.task(':jmhJar').outcome == SUCCESS
    }
}
