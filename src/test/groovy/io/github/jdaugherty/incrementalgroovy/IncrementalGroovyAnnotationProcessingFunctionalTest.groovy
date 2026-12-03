/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.jdaugherty.incrementalgroovy

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.attribute.FileTime

/**
 * Verifies incremental Groovy compilation when Java annotation processors are configured on the project
 * (Tier 1: {@code groovyOptions.javaAnnotationProcessing == false}, the default).
 */
class IncrementalGroovyAnnotationProcessingFunctionalTest extends Specification {
    static final List<String> GRADLE_VERSIONS = System.getProperty('testedGradleVersions', '').split(',').findAll()

    @TempDir
    File projectDir

    Map<String, FileTime> snapshot

    def setup() {
        file('settings.gradle') << """
            rootProject.name = 'ap-sample'
            include 'processor', 'impl'
        """
        file('processor/build.gradle') << """
            plugins { id 'java' }
        """
        implBuildFile(true)
    }

    void implBuildFile(boolean withPlugin, String extra = '') {
        file('impl/build.gradle').text = """
            plugins {
                id 'groovy'
                ${withPlugin ? "id 'io.github.jdaugherty.incremental-groovy'" : ''}
            }
            dependencies {
                implementation localGroovy()
                compileOnly project(':processor')
                annotationProcessor project(':processor')
            }
            tasks.withType(GroovyCompile).configureEach {
                options.incremental = true
                ${extra}
            }
        """
    }

    File file(String path) {
        File file = new File(projectDir, path)
        file.parentFile.mkdirs()
        return file
    }

    File groovySource(String body) {
        String name = (body =~ /(?:class|trait|interface)\s+(\w+)/)[0][1]
        File f = file("impl/src/main/groovy/${name}.groovy")
        f.text = body
        return f
    }

    File javaSource(String body) {
        String name = (body =~ /(?:class|interface|enum)\s+(\w+)/)[0][1]
        File f = file("impl/src/main/groovy/${name}.java")
        f.text = body
        return f
    }

    GradleRunner runner(String gradleVersion, String... arguments) {
        return GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withGradleVersion(gradleVersion)
            .withArguments(arguments.toList() + ['--stacktrace'])
    }

    BuildResult compile(String gradleVersion, String... arguments) {
        return runner(gradleVersion, ([':impl:compileGroovy'] + arguments.toList()) as String[]).build()
    }

    Map<String, FileTime> classFiles() {
        File classesDir = file('impl/build/classes/groovy/main')
        Map<String, FileTime> classFiles = [:]
        classesDir.eachFileRecurse { File f ->
            if (f.name.endsWith('.class')) {
                classFiles[classesDir.toPath().relativize(f.toPath()).toString() - '.class'] = Files.getLastModifiedTime(f.toPath())
            }
        }
        return classFiles
    }

    void takeSnapshot() {
        snapshot = classFiles()
    }

    Set<String> recompiledClasses() {
        return classFiles().findAll { name, time -> snapshot[name] != time }.keySet()
    }

    void isolatingProcessor() {
        file('processor/src/main/java/test/Iso.java').text = '''
            package test;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface Iso {
                String value() default "";
            }
        '''
        file('processor/src/main/java/test/IsoProcessor.java').text = '''
            package test;
            import javax.annotation.processing.*;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.*;
            import javax.tools.FileObject;
            import javax.tools.JavaFileObject;
            import javax.tools.StandardLocation;
            import java.io.IOException;
            import java.io.Writer;
            import java.util.Set;

            @SupportedAnnotationTypes("test.Iso")
            @SupportedSourceVersion(SourceVersion.RELEASE_17)
            public class IsoProcessor extends AbstractProcessor {
                @Override
                public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                    for (Element element : roundEnv.getElementsAnnotatedWith(Iso.class)) {
                        TypeElement type = (TypeElement) element;
                        String name = type.getSimpleName().toString();
                        String value = type.getAnnotation(Iso.class).value();
                        try {
                            JavaFileObject jfo = processingEnv.getFiler().createSourceFile(name + "Generated", type);
                            try (Writer w = jfo.openWriter()) {
                                w.write("public class " + name + "Generated { public static String value() { return \\"" + value + "\\"; } }\\n");
                            }
                            FileObject res = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", "META-INF/iso/" + name + ".txt", type);
                            try (Writer w = res.openWriter()) {
                                w.write(name + "=" + value + "\\n");
                            }
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }
                    return true;
                }
            }
        '''
        file('processor/src/main/resources/META-INF/services/javax.annotation.processing.Processor').text = 'test.IsoProcessor\n'
        file('processor/src/main/resources/META-INF/gradle/incremental.annotation.processors').text = 'test.IsoProcessor,isolating\n'
    }

    void aggregatingProcessor() {
        file('processor/src/main/java/test/Agg.java').text = '''
            package test;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface Agg {
                String value() default "";
            }
        '''
        file('processor/src/main/java/test/AggProcessor.java').text = '''
            package test;
            import javax.annotation.processing.*;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.*;
            import javax.tools.FileObject;
            import javax.tools.JavaFileObject;
            import javax.tools.StandardLocation;
            import java.io.IOException;
            import java.io.Writer;
            import java.util.*;

            @SupportedAnnotationTypes("test.Agg")
            @SupportedSourceVersion(SourceVersion.RELEASE_17)
            public class AggProcessor extends AbstractProcessor {
                private final Map<String, String> entries = new TreeMap<>();
                private final List<Element> origins = new ArrayList<>();

                @Override
                public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                    for (Element element : roundEnv.getElementsAnnotatedWith(Agg.class)) {
                        TypeElement type = (TypeElement) element;
                        entries.put(type.getSimpleName().toString(), type.getAnnotation(Agg.class).value());
                        origins.add(type);
                    }
                    if (roundEnv.processingOver() && !entries.isEmpty()) {
                        Element[] originArray = origins.toArray(new Element[0]);
                        try {
                            FileObject res = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", "META-INF/agg-index.txt", originArray);
                            try (Writer w = res.openWriter()) {
                                for (Map.Entry<String, String> entry : entries.entrySet()) {
                                    w.write(entry.getKey() + "=" + entry.getValue() + "\\n");
                                }
                            }
                            JavaFileObject jfo = processingEnv.getFiler().createSourceFile("AggRegistry", originArray);
                            try (Writer w = jfo.openWriter()) {
                                w.write("public class AggRegistry { public static int count() { return " + entries.size() + "; } }\\n");
                            }
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }
                    return true;
                }
            }
        '''
        file('processor/src/main/resources/META-INF/services/javax.annotation.processing.Processor').text = 'test.AggProcessor\n'
        file('processor/src/main/resources/META-INF/gradle/incremental.annotation.processors').text = 'test.AggProcessor,aggregating\n'
    }

    void nonIncrementalProcessor() {
        file('processor/src/main/java/test/NonInc.java').text = '''
            package test;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface NonInc {}
        '''
        file('processor/src/main/java/test/NonIncProcessor.java').text = '''
            package test;
            import javax.annotation.processing.*;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.*;
            import java.util.Set;

            @SupportedAnnotationTypes("test.NonInc")
            @SupportedSourceVersion(SourceVersion.RELEASE_17)
            public class NonIncProcessor extends AbstractProcessor {
                @Override
                public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                    return true;
                }
            }
        '''
        file('processor/src/main/resources/META-INF/services/javax.annotation.processing.Processor').text = 'test.NonIncProcessor\n'
    }

    def "Gradle #gradleVersion alone rejects incremental Groovy compilation when an annotation processor is configured"() {
        given:
        implBuildFile(false)
        nonIncrementalProcessor()
        groovySource("class A { String hello() { 'hi' } }")

        when:
        BuildResult result = runner(gradleVersion, ':impl:compileGroovy').buildAndFail()

        then:
        result.output.contains('Enabling incremental compilation and configuring Java annotation processors for Groovy compilation is not allowed')

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "compiles pure Groovy incrementally even when an annotation processor is configured on Gradle #gradleVersion"() {
        given:
        nonIncrementalProcessor()
        File a = groovySource("class A { String hello() { 'hi' } }")
        groovySource("class B { String bye() { 'bye' } }")
        compile(gradleVersion, '--configuration-cache')
        takeSnapshot()

        when:
        a.text = "class A { String hello() { 'hello' } }"
        BuildResult result = compile(gradleVersion, '--configuration-cache', '--info')

        then:
        result.output.contains('Reusing configuration cache.')
        result.output.contains('Incremental compilation of 1 classes')
        recompiledClasses() == ['A'] as Set

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "compiles joint Groovy and Java incrementally with an isolating annotation processor on Gradle #gradleVersion"() {
        given:
        isolatingProcessor()
        File a = javaSource('@test.Iso("v1") public class A {}')
        javaSource('@test.Iso("b1") public class B {}')
        File g = groovySource("class G { String msg() { 'one' } }")
        groovySource("class UsesA { A a }")
        compile(gradleVersion)

        expect:
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=v1'
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'
        file('impl/build/classes/groovy/main/AGenerated.class').file
        file('impl/build/classes/groovy/main/BGenerated.class').file

        when: 'an unrelated Groovy file changes'
        takeSnapshot()
        g.text = "class G { String msg() { 'two' } }"
        compile(gradleVersion)

        then: 'only the changed Groovy file is recompiled'
        recompiledClasses() == ['G'] as Set
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=v1'
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'

        when: 'an annotated Java file changes'
        takeSnapshot()
        a.text = '@test.Iso("v2") public class A {}'
        compile(gradleVersion)

        then: 'only A, its generated class, and its Groovy dependent are recompiled; B is untouched'
        recompiledClasses() == ['A', 'AGenerated', 'UsesA'] as Set
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=v2'
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'

        when: 'the annotated Java file and its dependent are deleted'
        takeSnapshot()
        assert a.delete()
        assert file('impl/src/main/groovy/UsesA.groovy').delete()
        compile(gradleVersion)

        then: 'its generated class and resource are removed while B stays intact'
        !file('impl/build/classes/groovy/main/A.class').exists()
        !file('impl/build/classes/groovy/main/AGenerated.class').exists()
        !file('impl/build/classes/groovy/main/META-INF/iso/A.txt').exists()
        file('impl/build/classes/groovy/main/B.class').file
        file('impl/build/classes/groovy/main/BGenerated.class').file
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'
        recompiledClasses().empty

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "compiles joint Groovy and Java incrementally with an aggregating annotation processor on Gradle #gradleVersion"() {
        given:
        aggregatingProcessor()
        File a = javaSource('@test.Agg("a1") public class AggA {}')
        File b = javaSource('@test.Agg("b1") public class AggB {}')
        File g = groovySource("class G { String msg() { 'one' } }")
        groovySource("class UsesAgg { int n() { AggRegistry.count() } }")
        compile(gradleVersion)

        expect:
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=a1', 'AggB=b1']
        file('impl/build/classes/groovy/main/AggRegistry.class').file

        when: 'an unrelated Groovy file changes (zero Java sources in incremental slice, while UsesAgg depends on AggRegistry)'
        takeSnapshot()
        g.text = "class G { String msg() { 'two' } }"
        compile(gradleVersion)

        then: 'AggRegistry is regenerated before Groovy compiles UsesAgg, without recompiling AggA or AggB'
        recompiledClasses() == ['G', 'AggRegistry', 'UsesAgg'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=a1', 'AggB=b1']

        when: 'one aggregated Java file changes'
        takeSnapshot()
        a.text = '@test.Agg("a2") public class AggA {}'
        compile(gradleVersion)

        then: 'only AggA, AggRegistry, and UsesAgg are recompiled while AggB is reprocessed from bytecode'
        recompiledClasses() == ['AggA', 'AggRegistry', 'UsesAgg'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=a2', 'AggB=b1']

        when: 'one aggregated Java file is deleted with no other changes'
        takeSnapshot()
        assert a.delete()
        compile(gradleVersion)

        then: 'AggA is removed and AggB is reprocessed to update the aggregated outputs and UsesAgg'
        !file('impl/build/classes/groovy/main/AggA.class').exists()
        recompiledClasses() == ['AggRegistry', 'UsesAgg'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggB=b1']

        when: 'the last aggregated Java file and its Groovy consumer are deleted'
        takeSnapshot()
        assert b.delete()
        assert file('impl/src/main/groovy/UsesAgg.groovy').delete()
        compile(gradleVersion)

        then: 'all aggregated outputs are removed'
        !file('impl/build/classes/groovy/main/AggB.class').exists()
        !file('impl/build/classes/groovy/main/AggRegistry.class').exists()
        !file('impl/build/classes/groovy/main/META-INF/agg-index.txt').exists()

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "falls back cleanly to full recompilation for a non-incremental processor in joint compilation on Gradle #gradleVersion"() {
        given:
        nonIncrementalProcessor()
        javaSource('@test.NonInc public class J {}')
        File g = groovySource("class G { String msg() { 'one' } }")
        groovySource("class H { String msg() { 'h' } }")
        compile(gradleVersion)
        takeSnapshot()

        when:
        g.text = "class G { String msg() { 'two' } }"
        BuildResult result = compile(gradleVersion, '--info')

        then:
        result.output.contains('Full recompilation is required because test.NonIncProcessor is not incremental')
        recompiledClasses() == ['J', 'G', 'H'] as Set

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "supports incremental annotation processing with groovyOptions.fork = false on Gradle #gradleVersion"() {
        given:
        implBuildFile(true, 'groovyOptions.fork = false')
        aggregatingProcessor()
        File a = javaSource('@test.Agg("a1") public class AggA {}')
        javaSource('@test.Agg("b1") public class AggB {}')
        File g = groovySource("class G { String msg() { 'one' } }")
        compile(gradleVersion)
        takeSnapshot()

        when:
        g.text = "class G { String msg() { 'two' } }"
        compile(gradleVersion)

        then:
        recompiledClasses() == ['G', 'AggRegistry'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=a1', 'AggB=b1']

        when:
        takeSnapshot()
        a.text = '@test.Agg("a2") public class AggA {}'
        compile(gradleVersion)

        then:
        recompiledClasses() == ['AggA', 'AggRegistry'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=a2', 'AggB=b1']

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "compiles Groovy incrementally with javaAnnotationProcessing = true and an isolating processor on Gradle #gradleVersion"() {
        given:
        implBuildFile(true, 'groovyOptions.javaAnnotationProcessing = true')
        isolatingProcessor()
        File a = groovySource('@test.Iso("g1") class A {}')
        groovySource('@test.Iso("b1") class B {}')
        File g = groovySource("class G { String msg() { 'one' } }")
        compile(gradleVersion)

        expect:
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=g1'
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'
        file('impl/build/classes/groovy/main/AGenerated.class').file
        file('impl/build/classes/groovy/main/BGenerated.class').file

        when: 'an unrelated Groovy file changes'
        takeSnapshot()
        g.text = "class G { String msg() { 'two' } }"
        compile(gradleVersion)

        then: 'only G is recompiled'
        recompiledClasses() == ['G'] as Set
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=g1'
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'

        when: 'an annotated Groovy file changes'
        takeSnapshot()
        a.text = '@test.Iso("g2") class A {}'
        compile(gradleVersion)

        then: 'only A and AGenerated are recompiled while B is untouched'
        recompiledClasses() == ['A', 'AGenerated'] as Set
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=g2'
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'

        when: 'the annotated Groovy file is deleted'
        takeSnapshot()
        assert a.delete()
        compile(gradleVersion)

        then: 'its generated class and resource are removed while B stays intact'
        !file('impl/build/classes/groovy/main/A.class').exists()
        !file('impl/build/classes/groovy/main/AGenerated.class').exists()
        !file('impl/build/classes/groovy/main/META-INF/iso/A.txt').exists()
        file('impl/build/classes/groovy/main/B.class').file
        file('impl/build/classes/groovy/main/BGenerated.class').file
        file('impl/build/classes/groovy/main/META-INF/iso/B.txt').text.trim() == 'B=b1'
        recompiledClasses().empty

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "compiles Groovy incrementally with javaAnnotationProcessing = true and an aggregating processor on Gradle #gradleVersion"() {
        given:
        implBuildFile(true, 'groovyOptions.javaAnnotationProcessing = true')
        aggregatingProcessor()
        File a = groovySource('@test.Agg("ga1") class AggA {}')
        File b = groovySource('@test.Agg("gb1") class AggB {}')
        File g = groovySource("class G { String msg() { 'one' } }")
        compile(gradleVersion)

        expect:
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=ga1', 'AggB=gb1']
        file('impl/build/classes/groovy/main/AggRegistry.class').file

        when: 'an unrelated Groovy file changes'
        takeSnapshot()
        g.text = "class G { String msg() { 'two' } }"
        compile(gradleVersion)

        then: 'only G and AggRegistry are recompiled while AggA and AggB are reprocessed from bytecode'
        recompiledClasses() == ['G', 'AggRegistry'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=ga1', 'AggB=gb1']

        when: 'an annotated Groovy file changes'
        takeSnapshot()
        a.text = '@test.Agg("ga2") class AggA {}'
        compile(gradleVersion)

        then: 'only AggA and AggRegistry are recompiled while AggB is reprocessed from bytecode'
        recompiledClasses() == ['AggA', 'AggRegistry'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggA=ga2', 'AggB=gb1']

        when: 'one annotated Groovy file is deleted with no other changes'
        takeSnapshot()
        assert a.delete()
        compile(gradleVersion)

        then: 'AggA is removed and AggB is reprocessed to update the aggregated outputs'
        !file('impl/build/classes/groovy/main/AggA.class').exists()
        recompiledClasses() == ['AggRegistry'] as Set
        file('impl/build/classes/groovy/main/META-INF/agg-index.txt').readLines() == ['AggB=gb1']

        when: 'the last annotated Groovy file is deleted'
        takeSnapshot()
        assert b.delete()
        compile(gradleVersion)

        then: 'all aggregated outputs are removed'
        !file('impl/build/classes/groovy/main/AggB.class').exists()
        !file('impl/build/classes/groovy/main/AggRegistry.class').exists()
        !file('impl/build/classes/groovy/main/META-INF/agg-index.txt').exists()

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "falls back cleanly to full recompilation with javaAnnotationProcessing = true for a non-incremental processor on Gradle #gradleVersion"() {
        given:
        implBuildFile(true, 'groovyOptions.javaAnnotationProcessing = true')
        nonIncrementalProcessor()
        File a = groovySource('@test.NonInc class A { String msg() { "one" } }')
        groovySource("class B { String msg() { 'b' } }")
        compile(gradleVersion)
        takeSnapshot()

        when:
        a.text = '@test.NonInc class A { String msg() { "two" } }'
        BuildResult result = compile(gradleVersion, '--info')

        then:
        result.output.contains('Full recompilation is required because test.NonIncProcessor is not incremental')
        recompiledClasses() == ['A', 'B'] as Set

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "cleans stale stubs with keepStubs = true and deletes orphaned stub class files on Groovy compilation failure on Gradle #gradleVersion"() {
        given:
        implBuildFile(true, '''
            groovyOptions.javaAnnotationProcessing = true
            groovyOptions.keepStubs = true
        ''')
        isolatingProcessor()
        File a = groovySource('@test.Iso("g1") class A { String hello() { "a" } }')
        File g = groovySource("class G { String msg() { 'one' } }")
        compile(gradleVersion)

        when: 'an unrelated Groovy file changes while stale stubs remain from keepStubs = true'
        takeSnapshot()
        g.text = "class G { String msg() { 'two' } }"
        compile(gradleVersion)

        then: 'only G is recompiled and A.class is untouched (not overwritten by a stale stub)'
        recompiledClasses() == ['G'] as Set
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=g1'

        when: 'a brand-new annotated Groovy class with an inner class fails in Groovy semantic analysis after javac compiles its stub'
        File broken = groovySource('''
            @test.Iso("broken")
            class BrokenNew {
                static class Nested {}
                void fail() {
                    UnknownTypeThatDoesNotExist x = null
                }
            }
        ''')
        runner(gradleVersion, ':impl:compileGroovy').buildAndFail()

        then: 'orphaned stub .class files (including inner classes) and generated AP outputs are rolled back'
        !file('impl/build/classes/groovy/main/BrokenNew.class').exists()
        !file('impl/build/classes/groovy/main/BrokenNew$Nested.class').exists()
        !file('impl/build/classes/groovy/main/BrokenNewGenerated.class').exists()
        !file('impl/build/classes/groovy/main/META-INF/iso/BrokenNew.txt').exists()

        when: 'the broken source is fixed'
        broken.text = '@test.Iso("fixed") class BrokenNew { static class Nested {} }'
        compile(gradleVersion)

        then: 'compilation succeeds incrementally with A still intact'
        file('impl/build/classes/groovy/main/BrokenNew.class').file
        file('impl/build/classes/groovy/main/BrokenNew$Nested.class').file
        file('impl/build/classes/groovy/main/META-INF/iso/BrokenNew.txt').text.trim() == 'BrokenNew=fixed'
        file('impl/build/classes/groovy/main/META-INF/iso/A.txt').text.trim() == 'A=g1'

        where:
        gradleVersion << GRADLE_VERSIONS
    }

    def "prefers stashed Groovy bytecode over freshly-written javac stubs when precompiled traits link recompiled classes under javaAnnotationProcessing = true on Gradle #gradleVersion"() {
        given:
        implBuildFile(true, 'groovyOptions.javaAnnotationProcessing = true')
        isolatingProcessor()
        File util = groovySource("class Util { static String zone(String id) { id?.trim() } }")
        groovySource('@test.Iso("z1") class ZoneError extends RuntimeException { String zone() { Util.zone("UTC") } }')
        groovySource('trait WithZone { private ZoneError error() { new ZoneError() }; String describe() { error().message } }')
        groovySource('class A implements WithZone { String zone() { Util.zone("UTC") } }')
        compile(gradleVersion)
        takeSnapshot()

        when: 'Util changes so ZoneError and A recompile while WithZone stays precompiled (javac writes stub ZoneError.class before trait linking)'
        util.text = "class Util { static String zone(String id) { id?.trim()?.toUpperCase() } }"
        compile(gradleVersion)

        then: 'WithZone stays precompiled, incremental compilation succeeds without stub shadowing, and ZoneError outputs are regenerated'
        recompiledClasses() == ['Util', 'ZoneError', 'ZoneErrorGenerated', 'A'] as Set
        file('impl/build/classes/groovy/main/META-INF/iso/ZoneError.txt').text.trim() == 'ZoneError=z1'

        where:
        gradleVersion << GRADLE_VERSIONS
    }
}
