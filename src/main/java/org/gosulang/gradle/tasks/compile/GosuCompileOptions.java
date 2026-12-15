package org.gosulang.gradle.tasks.compile;

import org.gradle.api.Incubating;
import org.gradle.api.tasks.Console;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.compile.BaseForkOptions;

import java.io.Serializable;

public class GosuCompileOptions implements Serializable {
  private static final long serialVersionUID = 0;

  //for some reason related to Java reflection, we need to name these private fields exactly like their getters/setters (no leading '_')
  private boolean checkedArithmetic = false;
  private boolean failOnError = true;
  private boolean fork = true;
  private BaseForkOptions forkOptions = new BaseForkOptions();
  private boolean verbose = false;
  private Integer maxwarns;
  private Integer maxerrs;
  private Integer parFactor;
  private Integer minParFiles;
  private boolean incrementalCompilation = false;
  private boolean abiChecking = false;

  /**
   * Tells whether the compilation task should fail if compile errors occurred. Defaults to {@code true}.
   * @return the failOnError property
   */
  @Input
  public boolean isFailOnError() {
    return failOnError;
  }

  /**
   * Sets whether the compilation task should fail if compile errors occurred. Defaults to {@code true}.
   * @param failOnError Fail the compilation task if compile errors occur
   */
  public void setFailOnError(boolean failOnError) {
    this.failOnError = failOnError;
  }

  /**
   * @return Whether to run the Gosu compiler in a separate process. Defaults to {@code true}.
   */
  @Input
  public boolean isFork() {
    return fork;
  }

  /**
   * @param fork Sets whether to run the Gosu compiler in a separate process. Defaults to {@code true}.
   */
  public void setFork(boolean fork) {
    this.fork = fork;
  }

  /**
   * @return options for running the Gosu compiler in a separate process. These options only take effect
   * if {@code fork} is set to {@code true}.
   */
  @Nested
  public BaseForkOptions getForkOptions() {
    return forkOptions;
  }

  /**
   * @param forkOptions Set these options for running the Gosu compiler in a separate process. These options only take effect
   * if {@code fork} is set to {@code true}.
   */
  public void setForkOptions(BaseForkOptions forkOptions) {
    this.forkOptions = forkOptions;
  }

  /**
   * @return Whether compilation with checked arithmetic operations is enabled or not. 
   */
  @Input
  public boolean isCheckedArithmetic() {
    return checkedArithmetic;
  }

  /**
   * If true, Gosu classes will be compiled with {@code -DcheckedArithmetic=true}.  Defaults to {@code false}.
   * @param checkedArithmetic Whether to compile with checked arithmetic
   */
  public void setCheckedArithmetic(boolean checkedArithmetic) {
    this.checkedArithmetic = checkedArithmetic;
  }
  
  /**
   * Sets whether the compilation task should use verbose logging. Defaults to {@code false}.
   * @param verbose Use verbose logging
   */
  public void setVerbose(boolean verbose) {
    this.verbose = verbose;
  }

  /**
   * @return Whether to use verbose logging. Defaults to {@code false}.
   */
  @Console
  public boolean isVerbose() {
    return verbose;
  }

  public void setMaxWarns(int maxwarns) {
    this.maxwarns = maxwarns;
  }

  /**
   * @return Max error threshold, if specified. May be null.
   */
  @Input
  @Optional
  public Integer getMaxWarns() {
    return maxwarns;
  }

  public void setMaxErrs(int maxerrs) {
    this.maxerrs = maxerrs;
  }

  /**
   * @return Max error threshold, if specified. May be null.
   */
  @Input
  @Optional
  public Integer getMaxErrs() {
    return maxerrs;
  }

  /**
   * Sets the number of compiler processes gosuc splits the source files across. Experimental. When not set,
   * or set to 1, gosuc compiles in a single process. gosuc rejects it together with incremental compilation.
   * Requires Gosu 1.18.17 or later.
   * @param parFactor The number of compiler processes
   */
  public void setParFactor(int parFactor) {
    this.parFactor = parFactor;
  }

  /**
   * @return The number of compiler processes gosuc splits the source files across, if specified. May be null.
   */
  @Input
  @Optional
  @Incubating
  public Integer getParFactor() {
    return parFactor;
  }

  /**
   * Sets the number of source files a compilation must exceed for {@code parFactor} to take effect; with fewer
   * files gosuc compiles in a single process. When not set, gosuc uses its own default.
   * Requires Gosu 1.18.17 or later.
   * @param minParFiles The number of source files a parallel compilation must exceed
   */
  public void setMinParFiles(int minParFiles) {
    this.minParFiles = minParFiles;
  }

  /**
   * @return The number of source files a compilation must exceed to run in parallel, if specified. May be null.
   */
  @Input
  @Optional
  @Incubating
  public Integer getMinParFiles() {
    return minParFiles;
  }

  /**
   * @return Whether incremental compilation is enabled. Defaults to {@code false}.
   */
  @Input
  public boolean isIncrementalCompilation() {
    return incrementalCompilation;
  }

  /**
   * Sets whether incremental compilation is enabled. Defaults to {@code false}.
   * When enabled, the compiler will track dependencies and only recompile affected files.
   * Requires Gosu 1.18.9 or later.
   * @param incrementalCompilation Enable incremental compilation
   */
  public void setIncrementalCompilation(boolean incrementalCompilation) {
    this.incrementalCompilation = incrementalCompilation;
  }

  /**
   * @return Whether ABI checking was requested. Defaults to {@code false}. Not a task input on its own:
   * it has no effect unless incremental compilation is on, see {@link #isAbiCheckingEffective()}.
   */
  @Internal
  public boolean isAbiChecking() {
    return abiChecking;
  }

  /**
   * Sets whether ABI checking is enabled in incremental compilation mode. Defaults to {@code false}.
   * A debugging aid while ABI checking is validated; it is ignored unless incremental compilation is enabled.
   * Requires Gosu 1.18.15 or later.
   * @param abiChecking Enable ABI checking
   */
  public void setAbiChecking(boolean abiChecking) {
    this.abiChecking = abiChecking;
  }

  /**
   * @return Whether gosuc is asked to check ABIs: ABI checking was requested and incremental compilation is
   * enabled. This, not {@link #isAbiChecking()}, is the task input, so toggling ABI checking on a
   * non-incremental build does not re-run the task.
   */
  @Input
  public boolean isAbiCheckingEffective() {
    return incrementalCompilation && abiChecking;
  }

}
