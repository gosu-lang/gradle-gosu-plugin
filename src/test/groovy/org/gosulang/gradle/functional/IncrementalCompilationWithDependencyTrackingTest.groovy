package org.gosulang.gradle.functional

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import spock.lang.Unroll

import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE

@Unroll
class IncrementalCompilationWithDependencyTrackingTest extends AbstractGosuPluginSpecification {
    private static final long SLEEP_MS = 200;

    File srcMainGosu
    File dependencyFile

    /**
     * The dep file with every real ABI digest replaced by a placeholder; NO_ABI_HASH stays literal.
     * Golden assertions pin the graph and which types carry a hash, not digest bytes.
     */
    private String normalizedDepFile() {
        dependencyFile.text.replaceAll(/"abi_hash": "[0-9a-f]{40}"/, '"abi_hash": "<abi_hash>"')
    }

    /**
     * Isolated Gradle user-home for tests that exercise the build cache, so
     * cache entries created here don't leak into other tests or other runs.
     * Mirrors the pattern in LocalBuildCacheTest.
     */
    @Rule
    TemporaryFolder testKitDir = new TemporaryFolder()

    /**
     * super#setup is invoked automatically
     * @return
     */
    def setup() {
        testKitDir.create()
        srcMainGosu = testProjectDir.newFolder('src', 'main', 'gosu')
        dependencyFile = new File(testProjectDir.root, 'build/tmp/gosuc-deps-compileGosu.json')
    }
    
    def 'Incremental compilation with dependency tracking [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()
        File baseClass = new File(srcMainGosu, 'BaseClass.gs')
        File derivedClass = new File(srcMainGosu, 'DerivedClass.gs')
        File independentClass = new File(srcMainGosu, 'IndependentClass.gs')
        baseClass << """
            class BaseClass {
                static var value : int = 42
                
                static function getValue() : int {
                    return value
                }
            }
            """
        
        derivedClass << """
            class DerivedClass extends BaseClass {
                static function getDoubleValue() : int {
                    return getValue() * 2
                }
            }
            """
        
        independentClass << """
            class IndependentClass {
                static function getConstant() : int {
                    return 100
                }
            }
            """
        
        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        
        then: 'All classes are compiled'
        result.task(':compileGosu').outcome == SUCCESS
        String buildOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        new File(buildOutput, 'BaseClass.class').exists()
        new File(buildOutput, 'DerivedClass.class').exists()
        new File(buildOutput, 'IndependentClass.class').exists()
        dependencyFile.exists()
        
        when: 'Modify BaseClass (which DerivedClass depends on)'
        // Record initial modification times
        long baseClassTime = new File(buildOutput, 'BaseClass.class').lastModified()
        long derivedClassTime = new File(buildOutput, 'DerivedClass.class').lastModified()
        long independentClassTime = new File(buildOutput, 'IndependentClass.class').lastModified()
        
        Thread.sleep(SLEEP_MS) // Ensure timestamp difference
        
        baseClass.setText('') // truncate
        baseClass << """
            class BaseClass {
                static var value : int = 42
                
                static function getValue() : int {
                    return value
                }
                
                static function getTripleValue() : int {
                    return value * 3
                }
            }
            """
        
        runner.withArguments('compileGosu', '-i')
        result = runner.build()
        
        then: 'Only BaseClass and DerivedClass are recompiled'
        result.task(':compileGosu').outcome == SUCCESS
        
        // BaseClass should be recompiled (newer timestamp)
        new File(buildOutput, 'BaseClass.class').lastModified() > baseClassTime
        
        // DerivedClass should be recompiled due to dependency
        new File(buildOutput, 'DerivedClass.class').lastModified() > derivedClassTime
        
        // IndependentClass should NOT be recompiled (same timestamp)
        new File(buildOutput, 'IndependentClass.class').lastModified() == independentClassTime
        
        when: 'Delete a file'
        derivedClass.delete()
        baseClassTime = new File(buildOutput, 'BaseClass.class').lastModified()
        independentClassTime = new File(buildOutput, 'IndependentClass.class').lastModified()
        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'Build succeeds and stale class file is deleted'
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'BaseClass.class').exists()
        new File(buildOutput, 'IndependentClass.class').exists()

        new File(buildOutput, 'BaseClass.class').lastModified() == baseClassTime
        new File(buildOutput, 'IndependentClass.class').lastModified() == independentClassTime
        and: 'DerivedClass.class is deleted (no stale class files)'
        !new File(buildOutput, 'DerivedClass.class').exists()
        
        where:
        gradleVersion << gradleVersionsToTest
    }
    
    def 'Incremental compilation disabled by default [Gradle #gradleVersion]'() {
        given:
        buildScript << getBasicBuildScriptForTesting()
        File baseClass = new File(srcMainGosu, 'BaseClass.gs')
        File derivedClass = new File(srcMainGosu, 'DerivedClass.gs')
        baseClass << """
            class BaseClass {
                protected static var value : int = 42
            }
            """
        
        derivedClass << """
            class DerivedClass extends BaseClass {
                static function getDoubleValue() : int {
                    return BaseClass.value * 2
                }
            }
            """
        
        when:
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        
        then: 'Compilation succeeds but no dependency file is created'
        result.task(':compileGosu').outcome == SUCCESS
        !dependencyFile.exists()

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Toggling ABI checking does not re-run a non-incremental compile [Gradle #gradleVersion]'() {
        given: 'incremental compilation off; ABI checking is read from a project property'
        buildScript << getBasicBuildScriptForTesting()
        buildScript << """
            compileGosu {
                gosuOptions.abiChecking = project.hasProperty('abiOn')
            }
            """
        new File(srcMainGosu, 'ClassA.gs') << """
            class ClassA {
                static function value() : int {
                    return 1
                }
            }
            """

        when:
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()
        BuildResult result = runner.build()

        then:
        result.task(':compileGosu').outcome == SUCCESS

        when: 'Turn ABI checking on'
        result = runner.withArguments('compileGosu', '-PabiOn', '-i').build()

        then: 'ABI checking is ignored without incremental compilation, so it is not a task input'
        result.task(':compileGosu').outcome == UP_TO_DATE

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Build cache round trip is unaffected by the absent dep file when incremental is off [Gradle #gradleVersion]'() {
        given: 'a non-incremental build - gosuc is never passed -dependency-file, so getDependencyFile(), an @Optional @OutputFile, is never produced'

        buildScript << getBasicBuildScriptForTesting()
        File baseClass = new File(srcMainGosu, 'BaseClass.gs')
        File derivedClass = new File(srcMainGosu, 'DerivedClass.gs')
        baseClass << """
            class BaseClass {
                protected static var value : int = 42
            }
            """

        derivedClass << """
            class DerivedClass extends BaseClass {
                static function getDoubleValue() : int {
                    return BaseClass.value * 2
                }
            }
            """

        when: 'the first build compiles and populates the local build cache'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withTestKitDir(testKitDir.root)
                .withPluginClasspath()
                .withArguments('compileGosu', '--build-cache', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        String buildOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then: 'the classes are produced and the dep file is not'
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'BaseClass.class').exists()
        new File(buildOutput, 'DerivedClass.class').exists()
        !dependencyFile.exists()

        when: 'the build runs again with no changes'
        result = runner.build()

        then: 'the permanently absent declared output does not force re-execution'
        result.task(':compileGosu').outcome == UP_TO_DATE
        !dependencyFile.exists()

        when: 'the build directory is wiped, so the next build must come from the cache'
        runner.withArguments('clean', '-i')
        runner.build()

        runner.withArguments('compileGosu', '--build-cache', '-i')
        result = runner.build()

        then: 'compileGosu is served from the cache and the classes are restored'
        result.task(':compileGosu').outcome == FROM_CACHE
        new File(buildOutput, 'BaseClass.class').exists()
        new File(buildOutput, 'DerivedClass.class').exists()

        and: 'the restore does not resurrect a dep file that was never stored'
        !dependencyFile.exists()

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Transitive dependency chain does not stop after one hop [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        // Chain: ClassA <- ClassB <- ClassC, every edge on the public API. gosuc only cascades
        // past a recompiled type when that type's ABI changed, so each link folds the previous
        // link's compile-time constant into a constant of its own: a new value for ClassA.BASE
        // changes ClassB's ABI, which in turn changes ClassC's.
        File classA = new File(srcMainGosu, 'ClassA.gs')
        File classB = new File(srcMainGosu, 'ClassB.gs')
        File classC = new File(srcMainGosu, 'ClassC.gs')

        classA << """
            class ClassA {
                public static final var BASE : int = 1
                static function value() : int {
                    return BASE
                }
            }
            """

        classB << """
            class ClassB {
                // ClassB re-exposes ClassA's constant on its public API
                public static final var DERIVED : int = ClassA.BASE + 10
                static function transitive() : int {
                    return ClassA.value() + 10
                }
            }
            """

        classC << """
            class ClassC {
                public static final var TOTAL : int = ClassB.DERIVED + 100
                static function entry() : int {
                    return ClassB.transitive() + 100
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        String buildOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then:
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'ClassA.class').exists()
        new File(buildOutput, 'ClassB.class').exists()
        new File(buildOutput, 'ClassC.class').exists()

        when: 'Modify ClassA (head of the chain): a new constant value, which its consumers fold'
        long classATime = new File(buildOutput, 'ClassA.class').lastModified()
        long classBTime = new File(buildOutput, 'ClassB.class').lastModified()
        long classCTime = new File(buildOutput, 'ClassC.class').lastModified()
        Thread.sleep(SLEEP_MS)

        classA.setText('') // truncate
        classA << """
            class ClassA {
                public static final var BASE : int = 2  // changed
                static function value() : int {
                    return BASE
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'ClassA is recompiled'
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'ClassA.class').lastModified() > classATime

        and: 'ClassB is recompiled (direct consumer of ClassA)'
        new File(buildOutput, 'ClassB.class').lastModified() > classBTime

        and: 'ClassC is recompiled, as it transitively depends on ClassA'
        new File(buildOutput, 'ClassC.class').lastModified() > classCTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Body-only edit recompiles the whole consumer chain only without ABI checking [Gradle #gradleVersion, abiChecking=#abiChecking]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting(abiChecking)

        // Chain: ClassA <- ClassB <- ClassC, every edge on the public API. The edit below changes
        // only ClassA's method body, so ClassA's ABI hash stays put: with ABI checking gosuc stops
        // after recompiling ClassA, without it gosuc recompiles the full transitive closure.
        File classA = new File(srcMainGosu, 'ClassA.gs')
        File classB = new File(srcMainGosu, 'ClassB.gs')
        File classC = new File(srcMainGosu, 'ClassC.gs')

        classA << """
            class ClassA {
                static function value() : int {
                    return 1
                }
            }
            """

        classB << """
            class ClassB {
                static function transitive() : int {
                    return ClassA.value() + 10
                }
            }
            """

        classC << """
            class ClassC {
                static function entry() : int {
                    return ClassB.transitive() + 100
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        String buildOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then:
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'ClassA.class').exists()
        new File(buildOutput, 'ClassB.class').exists()
        new File(buildOutput, 'ClassC.class').exists()

        when: 'Modify the body of ClassA (head of the chain), leaving its ABI unchanged'
        long classATime = new File(buildOutput, 'ClassA.class').lastModified()
        long classBTime = new File(buildOutput, 'ClassB.class').lastModified()
        long classCTime = new File(buildOutput, 'ClassC.class').lastModified()
        Thread.sleep(SLEEP_MS)

        classA.setText('') // truncate
        classA << """
            class ClassA {
                static function value() : int {
                    return 2  // changed
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'the plugin took the incremental path and forwarded the ABI checking choice to gosuc'
        result.task(':compileGosu').outcome == SUCCESS
        result.output.contains('Gosu incremental compilation started')
        result.output.contains('Incremental compilation: ABI checking is enabled') == abiChecking

        and: 'ClassA is recompiled'
        new File(buildOutput, 'ClassA.class').lastModified() > classATime

        and: 'its consumers are recompiled iff ABI checking is off'
        (new File(buildOutput, 'ClassB.class').lastModified() > classBTime) == !abiChecking
        (new File(buildOutput, 'ClassC.class').lastModified() > classCTime) == !abiChecking

        where:
        [gradleVersion, abiChecking] << [gradleVersionsToTest, [true, false]].combinations()
    }

    def 'Dependency file is restored from the Gradle build cache for incremental compilation [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        // Layout: ClassA <- ClassB (B consumes A), plus an UnrelatedC that
        // has no edge to either. The test exercises a clean+cache-restore
        // round trip and then changes ClassA's ABI. If the dep file rode
        // through the cache, the post-restore compileGosu uses the restored
        // graph and recompiles only ClassA and ClassB - UnrelatedC's
        // .class file stays untouched. If the dep file is NOT restored, the
        // compiler has no baseline graph and falls back to a full rebuild,
        // which would also recompile UnrelatedC and fail the negative
        // assertion below. UnrelatedC is the load-bearing signal.
        File classA = new File(srcMainGosu, 'ClassA.gs')
        File classB = new File(srcMainGosu, 'ClassB.gs')
        File unrelatedC = new File(srcMainGosu, 'UnrelatedC.gs')

        classA << """
            class ClassA {
                static function value() : int {
                    return 1
                }
            }
            """

        classB << """
            class ClassB {
                static function transitive() : int {
                    return ClassA.value() + 10
                }
            }
            """

        unrelatedC << """
            class UnrelatedC {
                static function standalone() : int {
                    return 42
                }
            }
            """

        when: 'Initial compilation populates the local build cache'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withTestKitDir(testKitDir.root)
                .withPluginClasspath()
                .withArguments('compileGosu', '--build-cache', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        String buildOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then: 'All classes compile and the dep file is written'
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'ClassA.class').exists()
        new File(buildOutput, 'ClassB.class').exists()
        new File(buildOutput, 'UnrelatedC.class').exists()
        dependencyFile.exists()

        and: 'the graph records the one real edge, with every compiled type registered and hashed'
        String expectedJson = """
  "dep_graph": {
    "ClassA": {
      "abi_hash": "<abi_hash>",
      "consumers": [
        "ClassB"
      ]
    },
    "ClassB": {
      "abi_hash": "<abi_hash>",
      "consumers": []
    },
    "UnrelatedC": {
      "abi_hash": "<abi_hash>",
      "consumers": []
    }
  }
}"""
        normalizedDepFile().contains(expectedJson)

        when: 'Wipe the build directory to simulate a fresh checkout, then restore via the build cache'
        String depFileContentBeforeWipe = dependencyFile.text
        runner.withArguments('clean', '-i')
        runner.build()

        runner.withArguments('compileGosu', '--build-cache', '-i')
        result = runner.build()

        then: 'compileGosu is restored from the cache, including the dep file'
        result.task(':compileGosu').outcome == FROM_CACHE
        new File(buildOutput, 'ClassA.class').exists()
        new File(buildOutput, 'ClassB.class').exists()
        new File(buildOutput, 'UnrelatedC.class').exists()

        and: 'The dep file is restored with the same content it had before the wipe'
        dependencyFile.exists()
        dependencyFile.text == depFileContentBeforeWipe

        when: 'Change ClassA ABI so the next compileGosu drives an incremental recompile off the restored dep file'
        long classATime = new File(buildOutput, 'ClassA.class').lastModified()
        long classBTime = new File(buildOutput, 'ClassB.class').lastModified()
        long unrelatedCTime = new File(buildOutput, 'UnrelatedC.class').lastModified()
        Thread.sleep(SLEEP_MS)

        classA.setText('') // truncate
        classA << """
            class ClassA {
                static function value() : int {
                    return 1
                }
                static function value2() : int { // new method - ABI change
                    return 2
                }
            }
            """

        runner.withArguments('compileGosu', '--build-cache', '-i')
        result = runner.build()

        then: 'ClassA is recompiled'
        result.task(':compileGosu').outcome == SUCCESS
        new File(buildOutput, 'ClassA.class').lastModified() > classATime

        and: 'ClassB is recompiled (direct consumer, edge survived the cache round trip)'
        new File(buildOutput, 'ClassB.class').lastModified() > classBTime

        and: 'UnrelatedC is NOT recompiled - the cache-restored dep file correctly excludes it from the cascade'
        new File(buildOutput, 'UnrelatedC.class').lastModified() == unrelatedCTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Deleting the dep file forces gosuc to re-run and regenerate it [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        // Two classes with a real dep edge so the regenerated dep file has
        // something non-trivial to record (not just an empty consumers map).
        File classA = new File(srcMainGosu, 'ClassA.gs')
        File classB = new File(srcMainGosu, 'ClassB.gs')

        classA << """
            class ClassA {
                static function value() : int {
                    return 1
                }
            }
            """

        classB << """
            class ClassB {
                static function consume() : int {
                    return ClassA.value() + 10
                }
            }
            """

        when: 'Initial compilation writes the dep file'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()
        String buildOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then:
        result.task(':compileGosu').outcome == SUCCESS
        dependencyFile.exists()
        new File(buildOutput, 'ClassA.class').exists()
        new File(buildOutput, 'ClassB.class').exists()

        when: 'Re-running with nothing changed is UP-TO-DATE (sanity check)'
        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then:
        result.task(':compileGosu').outcome == UP_TO_DATE

        when: 'Manually delete the dep file, simulating a stray rm or IDE clean'
        String depFileContentBefore = dependencyFile.text
        long classATime = new File(buildOutput, 'ClassA.class').lastModified()
        long classBTime = new File(buildOutput, 'ClassB.class').lastModified()
        Thread.sleep(SLEEP_MS) // ensure observable mtime difference on coarse filesystems

        assert dependencyFile.delete()

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'Gradle detects the missing @OutputFile and re-runs the task (not UP_TO_DATE)'
        result.task(':compileGosu').outcome == SUCCESS

        and: 'The dep file is regenerated'
        dependencyFile.exists()
        dependencyFile.text == depFileContentBefore

        and: 'ClassA.class was rewritten - full rebuild path'
        new File(buildOutput, 'ClassA.class').lastModified() > classATime

        and: 'ClassB.class was also rewritten - confirms every source went through gosuc, not just the ones with a known dep edge'
        new File(buildOutput, 'ClassB.class').lastModified() > classBTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Annotation reference on class header is tracked as a dependency [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        // Java annotation type co-located with the Gosu consumer
        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File annoFile = new File(srcMainJavaPkg, 'MyAnno.java')
        annoFile << """
            package com.example;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface MyAnno {
                String tag() default "v1";
            }
            """

        // Gosu class annotated with @com.example.MyAnno - note: no `uses` import,
        // so the annotation type appears ONLY inside an annotation expression.
        File consumerFile = new File(srcMainGosu, 'Consumer.gs')
        consumerFile << """
            @com.example.MyAnno("v1")
            class Consumer {
                static function id() : String {
                    return "consumer"
                }
            }
            """

        when: 'Initial compilation (compileJava + compileGosu)'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then:
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/MyAnno.class').exists()
        new File(gosuOutput, 'Consumer.class').exists()

        when: 'Modify the annotation type - add a new attribute (ABI change)'
        long annoTime = new File(javaOutput, 'com/example/MyAnno.class').lastModified()
        long consumerTime = new File(gosuOutput, 'Consumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        annoFile.setText('')
        annoFile << """
            package com.example;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface MyAnno {
                String tag() default "v1";
                String extra() default "added";   // new attribute - ABI change
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'MyAnno was recompiled by javac'
        new File(javaOutput, 'com/example/MyAnno.class').lastModified() > annoTime

        and: 'Consumer is recompiled as it carries @com.example.MyAnno'
        new File(gosuOutput, 'Consumer.class').lastModified() > consumerTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Nested Java annotation type change is detected by javaClassesDir tracking [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        // Java file containing a top-level class AND a nested annotation
        // type. Compilation produces TWO .class files:
        //   build/classes/java/main/com/example/Outer.class
        //   build/classes/java/main/com/example/Outer\$NestedAnno.class
        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File outerFile = new File(srcMainJavaPkg, 'Outer.java')
        outerFile << """
            package com.example;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            public class Outer {
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface NestedAnno {
                    String tag() default "v1";
                }
            }
            """

        File consumerFile = new File(srcMainGosu, 'Consumer.gs')
        consumerFile << """
            @com.example.Outer.NestedAnno("v1")
            class Consumer {
                static function id() : String {
                    return "consumer"
                }
            }
            """

        when: 'Initial compilation (compileJava emits both Outer and Outer\$NestedAnno)'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then: 'Both class files exist after the first compile'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').exists()
        new File(javaOutput, 'com/example/Outer$NestedAnno.class').exists()
        new File(gosuOutput, 'Consumer.class').exists()

        when: 'Modify the nested annotation - add a new attribute (ABI change)'
        // Editing the nested annotation rewrites BOTH Outer.class and
        // Outer$NestedAnno.class because javac recompiles the whole .java unit.
        long outerTime = new File(javaOutput, 'com/example/Outer.class').lastModified()
        long nestedAnnoTime = new File(javaOutput, 'com/example/Outer$NestedAnno.class').lastModified()
        long consumerTime = new File(gosuOutput, 'Consumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        outerFile.setText('')
        outerFile << """
            package com.example;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            public class Outer {
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface NestedAnno {
                    String tag() default "v1";
                    String extra() default "added";   // new attribute - ABI change
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'javac re-emits BOTH Outer.class and Outer\$NestedAnno.class'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').lastModified() > outerTime
        new File(javaOutput, 'com/example/Outer$NestedAnno.class').lastModified() > nestedAnnoTime

        and: 'Consumer is recompiled as it carries @Outer.NestedAnno'
        new File(gosuOutput, 'Consumer.class').lastModified() > consumerTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Nested Java class change is detected by javaClassesDir tracking [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File outerFile = new File(srcMainJavaPkg, 'Outer.java')
        outerFile << """
            package com.example;

            public class Outer {
                public static class Inner {
                    public static String tag() {
                        return "v1";
                    }
                }
            }
            """

        File consumerFile = new File(srcMainGosu, 'Consumer.gs')
        consumerFile << """
            uses com.example.Outer.Inner

            class Consumer {
                static function id() : String {
                    return Inner.tag()
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then: 'Both class files exist after the first compile'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').exists()
        new File(javaOutput, 'com/example/Outer$Inner.class').exists()
        new File(gosuOutput, 'Consumer.class').exists()

        when: 'Modify the nested class - new public method (ABI change)'
        long outerTime = new File(javaOutput, 'com/example/Outer.class').lastModified()
        long innerTime = new File(javaOutput, 'com/example/Outer$Inner.class').lastModified()
        long consumerTime = new File(gosuOutput, 'Consumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        outerFile.setText('')
        outerFile << """
            package com.example;

            public class Outer {
                public static class Inner {
                    public static String tag() {
                        return "v2";
                    }
                    public static int newApi() {     // new public method - ABI change
                        return 42;
                    }
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'javac re-emits BOTH Outer.class and Outer\$Inner.class'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').lastModified() > outerTime
        new File(javaOutput, 'com/example/Outer$Inner.class').lastModified() > innerTime

        and: 'Consumer is recompiled as it uses Outer.Inner.tag()'
        new File(gosuOutput, 'Consumer.class').lastModified() > consumerTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Nested Java class change must not recompile unrelated Gosu sources [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File outerFile = new File(srcMainJavaPkg, 'Outer.java')
        outerFile << """
            package com.example;

            public class Outer {
                public static class Inner {
                    public static String tag() {
                        return "v1";
                    }
                }
            }
            """

        File referringConsumer = new File(srcMainGosu, 'ReferringConsumer.gs')
        referringConsumer << """
            uses com.example.Outer.Inner

            class ReferringConsumer {
                static function id() : String {
                    return Inner.tag()
                }
            }
            """

        // UnrelatedConsumer does NOT reference Outer or Outer.Inner.
        // With a correct dep graph its .class file should remain untouched
        // when Outer.Inner changes.
        File unrelatedConsumer = new File(srcMainGosu, 'UnrelatedConsumer.gs')
        unrelatedConsumer << """
            class UnrelatedConsumer {
                static function id() : String {
                    return "unrelated"
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then: 'All class files exist after the first compile'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').exists()
        new File(javaOutput, 'com/example/Outer$Inner.class').exists()
        new File(gosuOutput, 'ReferringConsumer.class').exists()
        new File(gosuOutput, 'UnrelatedConsumer.class').exists()

        when: 'Modify the nested class - new public method (ABI change)'
        long referringTime = new File(gosuOutput, 'ReferringConsumer.class').lastModified()
        long unrelatedTime = new File(gosuOutput, 'UnrelatedConsumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        outerFile.setText('')
        outerFile << """
            package com.example;

            public class Outer {
                public static class Inner {
                    public static String tag() {
                        return "v2";
                    }
                    public static int newApi() {
                        return 42;
                    }
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'ReferringConsumer IS recompiled'
        result.task(':compileGosu').outcome == SUCCESS
        new File(gosuOutput, 'ReferringConsumer.class').lastModified() > referringTime

        and: 'UnrelatedConsumer should not br recompiled, as it has no edge to Outer.Inner'
        new File(gosuOutput, 'UnrelatedConsumer.class').lastModified() == unrelatedTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Nested Java annotation type change must not recompile unrelated Gosu sources [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File outerFile = new File(srcMainJavaPkg, 'Outer.java')
        outerFile << """
            package com.example;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            public class Outer {
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface NestedAnno {
                    String tag() default "v1";
                }
            }
            """

        File annotatedConsumer = new File(srcMainGosu, 'AnnotatedConsumer.gs')
        annotatedConsumer << """
            @com.example.Outer.NestedAnno("v1")
            class AnnotatedConsumer {
                static function id() : String {
                    return "annotated"
                }
            }
            """

        File unrelatedConsumer = new File(srcMainGosu, 'UnrelatedConsumer.gs')
        unrelatedConsumer << """
            class UnrelatedConsumer {
                static function id() : String {
                    return "unrelated"
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then:
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').exists()
        new File(javaOutput, 'com/example/Outer$NestedAnno.class').exists()
        new File(gosuOutput, 'AnnotatedConsumer.class').exists()
        new File(gosuOutput, 'UnrelatedConsumer.class').exists()

        when: 'Modify the nested annotation - add a new attribute (ABI change)'
        long annotatedTime = new File(gosuOutput, 'AnnotatedConsumer.class').lastModified()
        long unrelatedTime = new File(gosuOutput, 'UnrelatedConsumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        outerFile.setText('')
        outerFile << """
            package com.example;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            public class Outer {
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface NestedAnno {
                    String tag() default "v1";
                    String extra() default "added";
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'AnnotatedConsumer IS recompiled (correct outcome, exercised today via fallback)'
        result.task(':compileGosu').outcome == SUCCESS
        new File(gosuOutput, 'AnnotatedConsumer.class').lastModified() > annotatedTime

        and: 'UnrelatedConsumer is not recompiled'
        new File(gosuOutput, 'UnrelatedConsumer.class').lastModified() == unrelatedTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Top-level Java type change does not over-recompile unrelated Gosu sources [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File targetFile = new File(srcMainJavaPkg, 'Target.java')
        targetFile << """
            package com.example;

            public class Target {
                public static String tag() {
                    return "v1";
                }
            }
            """

        File referringConsumer = new File(srcMainGosu, 'ReferringConsumer.gs')
        referringConsumer << """
            uses com.example.Target

            class ReferringConsumer {
                static function id() : String {
                    return Target.tag()
                }
            }
            """

        File unrelatedConsumer = new File(srcMainGosu, 'UnrelatedConsumer.gs')
        unrelatedConsumer << """
            class UnrelatedConsumer {
                static function id() : String {
                    return "unrelated"
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then:
        result.task(':compileGosu').outcome == SUCCESS
        new File(gosuOutput, 'ReferringConsumer.class').exists()
        new File(gosuOutput, 'UnrelatedConsumer.class').exists()

        when: 'Modify the target Java type - new public method (ABI change)'
        long referringTime = new File(gosuOutput, 'ReferringConsumer.class').lastModified()
        long unrelatedTime = new File(gosuOutput, 'UnrelatedConsumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        targetFile.setText('')
        targetFile << """
            package com.example;

            public class Target {
                public static String tag() {
                    return "v2";
                }
                public static int newApi() {
                    return 42;
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'ReferringConsumer IS recompiled'
        result.task(':compileGosu').outcome == SUCCESS
        new File(gosuOutput, 'ReferringConsumer.class').lastModified() > referringTime

        and: 'UnrelatedConsumer is NOT recompiled - dep graph correctly excludes it'
        new File(gosuOutput, 'UnrelatedConsumer.class').lastModified() == unrelatedTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Java type with no Gosu consumers does not recompile every Gosu source [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File orphan = new File(srcMainJavaPkg, 'Orphan.java')
        orphan << """
            package com.example;

            public class Orphan {
                public static String tag() {
                    return "v1";
                }
            }
            """

        // Neither Gosu class references Orphan, or each other.
        File alphaClass = new File(srcMainGosu, 'AlphaClass.gs')
        alphaClass << """
            class AlphaClass {
                static function id() : String {
                    return "alpha"
                }
            }
            """

        File betaClass = new File(srcMainGosu, 'BetaClass.gs')
        betaClass << """
            class BetaClass {
                static function id() : String {
                    return "beta"
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')

        then:
        result.task(':compileGosu').outcome == SUCCESS
        new File(gosuOutput, 'AlphaClass.class').exists()
        new File(gosuOutput, 'BetaClass.class').exists()

        when: 'The orphan Java type gets an ABI change'
        long alphaTime = new File(gosuOutput, 'AlphaClass.class').lastModified()
        long betaTime = new File(gosuOutput, 'BetaClass.class').lastModified()
        Thread.sleep(SLEEP_MS)

        orphan.setText('')
        orphan << """
            package com.example;

            public class Orphan {
                public static String tag() {
                    return "v2";
                }
                public static int newApi() {
                    return 42;
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'The plugin drove a selective build and named the changed Java type'
        result.task(':compileGosu').outcome == SUCCESS
        result.output.contains('Gosu incremental compilation started')
        result.output.contains('Java type changed: com.example.Orphan')

        and: 'No full rebuild was requested by the plugin -- the change set was complete and non-empty'
        !result.output.contains('Gosu full recompilation is required')

        and: 'No Gosu source was recompiled, as none of them consumes the Java type'
        new File(gosuOutput, 'AlphaClass.class').lastModified() == alphaTime
        new File(gosuOutput, 'BetaClass.class').lastModified() == betaTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Unrelated sibling .class insertion must not report existing Java types as removed [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File betaFile = new File(srcMainJavaPkg, 'Beta.java')
        File charlieFile = new File(srcMainJavaPkg, 'Charlie.java')
        betaFile << """
            package com.example;
            public class Beta {
                public static String tag() { return "beta"; }
            }
            """
        charlieFile << """
            package com.example;
            public class Charlie {
                public static String tag() { return "charlie"; }
            }
            """

        File consumerFile = new File(srcMainGosu, 'Consumer.gs')
        consumerFile << """
            uses com.example.Charlie

            class Consumer {
                static function id() : String {
                    return Charlie.tag()
                }
            }
            """

        when: 'Initial compilation with Beta and Charlie only'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then: 'Both classes exist after the first compile'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Beta.class').exists()
        new File(javaOutput, 'com/example/Charlie.class').exists()

        when: 'Add a new, alphabetically-earlier, unrelated sibling class -- Beta and Charlie are untouched'
        Thread.sleep(SLEEP_MS)
        File alphaFile = new File(srcMainJavaPkg, 'Alpha.java')
        alphaFile << """
            package com.example;
            public class Alpha {
                public static String tag() { return "alpha"; }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'The build succeeds and Alpha is compiled'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Alpha.class').exists()

        and: 'Beta and Charlie -- untouched on disk -- must NEVER be reported as removed types, even ' +
             'though the positional classpath diff misaligns their fingerprint-list slot because ' +
             'Alpha now sorts before them'
        !result.output.contains('Java type removed: com.example.Beta')
        !result.output.contains('Java type removed: com.example.Charlie')

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Nested Java class producer is recorded in dep file using $ separator [Gradle #gradleVersion]'() {
        given:
        buildScript << getIncrementalBuildScriptForTesting()

        File srcMainJavaPkg = new File(testProjectDir.root, 'src/main/java/com/example')
        srcMainJavaPkg.mkdirs()
        File outerFile = new File(srcMainJavaPkg, 'Outer.java')
        outerFile << """
            package com.example;

            public class Outer {
                public static class Inner {
                    public String tag() {
                        return "v1";
                    }
                }
            }
            """

        File consumerPkgDir = new File(srcMainGosu, 'com/example')
        consumerPkgDir.mkdirs()
        File consumerFile = new File(consumerPkgDir, 'Consumer.gs')
        consumerFile << """
            package com.example

            class Consumer {
                static function id() : String {
                    return new Outer.Inner().tag()
                }
            }
            """

        when: 'Initial compilation'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu', '-i')
                .withGradleVersion(gradleVersion)
                .forwardOutput()

        BuildResult result = runner.build()

        String gosuOutput = asPath([testProjectDir.root.absolutePath] + expectedOutputDir(gradleVersion) + 'main')
        String javaOutput = asPath([testProjectDir.root.absolutePath, 'build', 'classes', 'java', 'main'])

        then: 'Both Java class files and the Gosu consumer compile, and the dep file exists'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').exists()
        new File(javaOutput, 'com/example/Outer$Inner.class').exists()
        new File(gosuOutput, 'com/example/Consumer.class').exists()
        dependencyFile.exists()

        and: 'Dep file matches the golden form - inner-class producer uses $, not .; Java types carry no ABI hash'
        String actualJson = normalizedDepFile()

        String expectedJson = """
  "dep_graph": {
    "com.example.Consumer": {
      "abi_hash": "<abi_hash>",
      "consumers": []
    },
    "com.example.Outer": {
      "abi_hash": "NO_ABI_HASH",
      "consumers": [
        "com.example.Consumer"
      ]
    },
    "com.example.Outer\$Inner": {
      "abi_hash": "NO_ABI_HASH",
      "consumers": [
        "com.example.Consumer"
      ]
    }
  }
}"""

        actualJson.contains(expectedJson)

        when: 'Modify the nested class - new public method (ABI change)'
        long outerTime = new File(javaOutput, 'com/example/Outer.class').lastModified()
        long innerTime = new File(javaOutput, 'com/example/Outer$Inner.class').lastModified()
        long consumerTime = new File(gosuOutput, 'com/example/Consumer.class').lastModified()
        Thread.sleep(SLEEP_MS)

        outerFile.setText('')
        outerFile << """
            package com.example;

            public class Outer {
                public static class Inner {
                    public String tag() {
                        return "v2";
                    }
                    public int newApi() {
                        return 42;
                    }
                }
            }
            """

        runner.withArguments('compileGosu', '-i')
        result = runner.build()

        then: 'Consumer is recompiled because the Outer$Inner edge survived in the dep graph'
        result.task(':compileGosu').outcome == SUCCESS
        new File(javaOutput, 'com/example/Outer.class').lastModified() > outerTime
        new File(javaOutput, 'com/example/Outer$Inner.class').lastModified() > innerTime
        new File(gosuOutput, 'com/example/Consumer.class').lastModified() > consumerTime

        where:
        gradleVersion << gradleVersionsToTest
    }

    def 'Dependency file format uses FQCNs not file paths [Gradle #gradleVersion]'() {
        given: 'A build script with incremental compilation enabled'
        buildScript << getIncrementalBuildScriptForTesting()

        and: 'Create Gosu classes with a dependency relationship in a package'
        File packageDir = new File(srcMainGosu, 'com/example')
        packageDir.mkdirs()

        File producer = new File(packageDir, 'Producer.gs')
        File consumer1 = new File(packageDir, 'Consumer1.gs')
        File consumer2 = new File(packageDir, 'Consumer2.gs')

        producer << """
            package com.example

            class Producer {
                static function getMessage() : String {
                    return "hello"
                }
            }
            """

        consumer1 << """
            package com.example

            uses com.example.Producer

            class Consumer1 {
                static function use() : String {
                    return Producer.getMessage()
                }
            }
            """

        consumer2 << """
            package com.example

            uses com.example.Producer

            class Consumer2 {
                static function use() : String {
                    return Producer.getMessage()
                }
            }
            """

        when: 'Compile the project'
        GradleRunner runner = GradleRunner.create()
                .withProjectDir(testProjectDir.root)
                .withPluginClasspath()
                .withArguments('clean', 'compileGosu')
                .withGradleVersion(gradleVersion)

        BuildResult result = runner.build()

        then: 'Build succeeds and dependency file is created'
        result.task(':compileGosu').outcome == SUCCESS
        dependencyFile.exists()

        and: 'Dependency file has correct JSON format with FQCNs'
        String actualJson = normalizedDepFile()

        // The exact format we expect (all types are registered, even with empty arrays)
        // Common types like java.lang.Object, java.lang.String, etc. are omitted as noise
        // Note: All compiled types are registered to ensure proper tracking
        String expectedJson = """
  "dep_graph": {
    "com.example.Consumer1": {
      "abi_hash": "<abi_hash>",
      "consumers": []
    },
    "com.example.Consumer2": {
      "abi_hash": "<abi_hash>",
      "consumers": []
    },
    "com.example.Producer": {
      "abi_hash": "<abi_hash>",
      "consumers": [
        "com.example.Consumer1",
        "com.example.Consumer2"
      ]
    }
  }
}"""

        actualJson.contains(expectedJson)

        where:
        gradleVersion << gradleVersionsToTest
    }
}
