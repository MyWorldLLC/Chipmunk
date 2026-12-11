/*
 * Copyright (C) 2026 MyWorld, LLC
 * All rights reserved.
 *
 * This file is part of Chipmunk.
 *
 * Chipmunk is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Chipmunk is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Chipmunk.  If not, see <https://www.gnu.org/licenses/>.
 */

package chipmunk.vm.hazel;

import chipmunk.ChipmunkException;
import chipmunk.binary.BinaryFormatException;
import chipmunk.runtime.*;
import chipmunk.vm.HeapOverflowError;
import chipmunk.vm.ModuleLoader;
import chipmunk.vm.Uncatchable;
import chipmunk.vm.hazel.instructions.Goto;
import chipmunk.vm.hazel.invoke.Linker;
import chipmunk.vm.invoke.AllowChipmunkLinkage;

import java.io.IOException;
import java.util.*;
import java.util.stream.Stream;

/**
 * Hazel is the low-level VM. It holds the entire runtime state for a single script. Only one thread may access an instance
 * of a Hazel VM at a time, with the exception of specifically marked methods (such as getting status & yielding).
 */
public class HazelVM {

    public static final int DEFAULT_FIBER_COUNT_LIMIT = 128;

    public enum State {
        NEW, RUNNING, SUSPENDED, EXITED
    }

    protected State state = State.NEW;
    protected EntryPoint entryPoint = EntryPoint.DEFAULT;
    protected final Deque<Fiber> fibers = new ArrayDeque<>();
    protected final Map<String, ChipmunkModule> modules = new HashMap<>();
    protected final ModuleLoader moduleLoader;

    protected final Limits limits;
    protected final MemoryStats memoryStats;
    protected final Heap heap;

    protected Fiber currentFiber;
    protected Fiber lastFiber;

    protected final Linker linker;

    protected volatile boolean yieldRequested;

    public HazelVM(ModuleLoader moduleLoader, Limits limits) {
        this.moduleLoader = moduleLoader;
        this.limits = limits;
        memoryStats = new MemoryStats();
        heap = new Heap(this, Math.min(limits.heapSlots(), Heap.DEFAULT_INITIAL_HEAP_SIZE));
        linker = new Linker();
    }

    public HazelVM(ModuleLoader moduleLoader) {
        this(moduleLoader, new Limits());
    }

    public ScriptResult run(){
        try{
            if(state == State.NEW || state == State.EXITED) {
                var module = (CModule) getModule(entryPoint.module());
                if(module == null){
                    throw new IllegalStateException("Entry point module " + entryPoint.module() + " not found");
                }

                if(module.getMethod(entryPoint.method()) == null){
                    throw new IllegalStateException("Entry point method " + entryPoint.method() + " not found");
                }
                var maybeInit = fibers.peekLast();
                var entryFiber = spawnFiber(module, entryPoint.method());
                if(state == State.NEW && maybeInit != null){
                    // If this is a new VM and there are fibers on the stack, that means that they are module initializers.
                    // The last initializer to be pushed will be the main module, so block execution of the main method until
                    // that fiber has completed. We have to do this here rather than relying on the fiber blocking done by
                    // getModule() since we can't spawn the main run fiber until after getModule() returns.
                    maybeInit.blockOther(entryFiber);
                }
            }

            state = State.RUNNING;

            // As long as we have fibers in the queue, run until a fiber yields. Optional.empty() is returned until
            // the last fiber exits, at which point the result is boxed and returned.
            currentFiber = nextFiber();
            while (!fibers.isEmpty() || currentFiber != null) {
                if(currentFiber != null){
                    runFiber(currentFiber);
                    lastFiber = currentFiber;
                    var yielded = checkAndClearYield();
                    if(lastFiber.state() != Fiber.State.COMPLETED && yielded){
                        state = State.SUSPENDED;
                        return ScriptResult.empty(); // This fiber yielded or blocked due to an external request
                    }
                }else{
                    // There are still fibers in the queue but none are currently runnable (all are blocked, sleeping, etc.)
                    return ScriptResult.empty();
                }
                currentFiber = nextFiber();
            }

            state = State.EXITED;

            // Return empty when yielded, return value of last fiber when normal exit happens.
            var value = lastFiber.lastReturned();
            return ScriptResult.of(toHostValue(value));

        } catch (Throwable t) {
            throw t;
        }
    }

    private Fiber nextFiber() {
        var it = fibers.iterator();
        while (it.hasNext()) {
            var fiber = it.next();
            if (fiber.state() == Fiber.State.RUNNABLE) {
                it.remove();
                return fiber;
            }else if(fiber.state() == Fiber.State.SLEEPING){
                if(fiber.sleepExpired(System.nanoTime())){
                    // Done with sleep, so clear status and return this fiber.
                    fiber.sleep(0, 0);
                    it.remove();
                    return fiber;
                }
            }
        }
        return null;
    }

    public void sleep(long millis){
        currentFiber.sleep(System.nanoTime(), millis);
        this.yield();
    }

    /**
     * This can be called by any thread
     */
    public void clearSleep(Fiber f){
        f.sleep(0, 0);
    }

    public Fiber currentFiber(){
        return currentFiber;
    }

    public Limits limits() {
        return limits;
    }

    public MemoryStats memoryStats() {
        return memoryStats;
    }

    public State state(){
        return state;
    }

    public Heap heap(){
        return heap;
    }

    private void enqueue(Fiber fiber){
        fibers.add(fiber);
    }

    public Stream<Fiber> allFibers(){
        return Stream.concat(
                Stream.ofNullable(currentFiber),
                fibers.stream()
        ).distinct();
    }

    public Stream<CModule> allCModules(){
        return modules.values().stream()
                .filter(chipmunkModule -> chipmunkModule instanceof CModule)
                .map(chipmunkModule -> (CModule) chipmunkModule);
    }

    public Fiber spawnFiber(CObject self, String name, Object... args){
        var convertedArgs = new double[args.length + 1];
        convertedArgs[0] = fromHostValue(self);
        for(int i = 0; i < args.length; i++){
            convertedArgs[i + 1] = fromHostValue(args[i]);
        }
        var cls = (CClass) heap.read(self.classPtr());
        var method = cls.findMethod(cls.instanceMethodDefs(), name, convertedArgs.length);
        return spawnFiber(method, convertedArgs);
    }

    public Fiber spawnFiber(CModule self, String name, Object... args){
        var convertedArgs = new double[args.length + 1];
        convertedArgs[0] = fromHostValue(self);
        for(int i = 0; i < args.length; i++){
            convertedArgs[i + 1] = fromHostValue(args[i]);
        }
        var method = self.getMethod(name, convertedArgs.length);
        return spawnFiber(method, convertedArgs);
    }

    public Fiber spawnFiber(CClass self, String name, Object... args){
        var convertedArgs = new double[args.length + 1];
        convertedArgs[0] = fromHostValue(self);
        for(int i = 0; i < args.length; i++){
            convertedArgs[i + 1] = fromHostValue(args[i]);
        }
        var method = self.findMethod(self.sharedMethodDefs(), name, convertedArgs.length);
        return spawnFiber(method, convertedArgs);
    }

    protected Fiber spawnFiber(CMethod method, double... args){
        if(!limits.canSpawn(fibers.size())){
            throw new ChipmunkException(currentFiber, "Cannot spawn fiber, fiber limit has been reached");
        }
        var fiber = new Fiber(this, method);
        for(int i = 0; i < args.length; i++){
            fiber.stack[i] = args[i];
        }
        fiber.pushCallFrame(method, 0);
        enqueue(fiber);
        return fiber;
    }

    /**
     * Dispatch loop uses the "Nostradamus Distributor" pattern. The technical motivation and explanation for this
     * pattern is available at:
     * <a href="http://www.emulators.com/docs/nx25_nostradamus.htm">...</a>
     * <p>
     * In some benchmarks this will not have much (if any) impact, but in others the speedup is dramatic. The highest
     * measured speedup was a factor of ~3x better than without it. This is supported by using a negative IP target for
     * "hot loop" branches. This allows the interpreter's dispatch loop  to mirror (from the perspective of the CPU
     * branch predictor) the HVM instructions, allowing the branch predictor to correctly predict which HVM instruction
     * will be dispatched next.
     */
    protected void runFiber(Fiber fiber){
        while(!checkYield() && !fiber.completed()){
            var frame = fiber.currentFrame();
            var ip = frame.ip;
            var bp = frame.bp;

            if(frame.continuation != null) {
                frame.continuation.resume(fiber, frame);
                continue;
            }

            var code = frame.method.code();
            /*System.out.println("======================");
            for(int i = 0; i < code.length; i++){
                System.out.println(i + ": " + code[i]);
            }
            System.out.println("======================");
            System.out.println("Executing " + frame.method.name() + " IP: " + ip + " BP: " + bp);
            System.out.println(dumpStack(fiber, bp, code[Math.abs(ip)].sp));*/

            while(Math.abs(ip) < code.length){
                // Function calls, returns, loops, etc. will all cause this to be hit frequently.
                if(checkYield()){
                    ip = Math.abs(ip);
                    frame.ip = ip;
                    break;
                }
                try {
                    ip = Math.abs(ip);
                    var op = code[ip];
                    //System.out.println(op.toString() + " IP: " + ip + " BP: " + bp + " SP: " + op.sp + ": " + dumpStack(fiber, bp, code[Math.abs(ip)].sp));
                    ip = op.apply(fiber, ip, bp);
                    if(ip >= 0){
                        op = code[ip];
                        ip = op.apply(fiber, ip, bp);
                        if(ip >= 0){
                            op = code[ip];
                            ip = op.apply(fiber, ip, bp);
                            if(ip >= 0){
                                op = code[ip];
                                ip = op.apply(fiber, ip, bp);
                                if(ip >= 0){
                                    op = code[ip];
                                    ip = op.apply(fiber, ip, bp);
                                    if(ip >= 0){
                                        op = code[ip];
                                        ip = op.apply(fiber, ip, bp);
                                        if(ip >= 0){
                                            op = code[ip];
                                            ip = op.apply(fiber, ip, bp);
                                            if(ip >= 0){
                                                op = code[ip];
                                                ip = op.apply(fiber, ip, bp);
                                                if(ip >= 0){
                                                    op = code[ip];
                                                    ip = op.apply(fiber, ip, bp);
                                                    if(ip >= 0){
                                                        op = code[ip];
                                                        ip = op.apply(fiber, ip, bp);
                                                        if(ip >= 0){
                                                            op = code[ip];
                                                            ip = op.apply(fiber, ip, bp);
                                                            if(ip >= 0){
                                                                op = code[ip];
                                                                ip = op.apply(fiber, ip, bp);
                                                                if(ip >= 0){
                                                                    op = code[ip];
                                                                    ip = op.apply(fiber, ip, bp);
                                                                    if(ip >= 0){
                                                                        op = code[ip];
                                                                        ip = op.apply(fiber, ip, bp);
                                                                        if(ip >= 0){
                                                                            op = code[ip];
                                                                            ip = op.apply(fiber, ip, bp);
                                                                            if(ip >= 0){
                                                                                op = code[ip];
                                                                                ip = op.apply(fiber, ip, bp);
                                                                                if(ip >= 0){
                                                                                    op = code[ip];
                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                    if(ip >= 0){
                                                                                        op = code[ip];
                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                        if(ip >= 0){
                                                                                            op = code[ip];
                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                            if(ip >= 0){
                                                                                                op = code[ip];
                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                if(ip >= 0){
                                                                                                    op = code[ip];
                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                    if(ip >= 0){
                                                                                                        op = code[ip];
                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                        if(ip >= 0){
                                                                                                            op = code[ip];
                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                            if(ip >= 0){
                                                                                                                op = code[ip];
                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                if(ip >= 0){
                                                                                                                    op = code[ip];
                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                    if(ip >= 0){
                                                                                                                        op = code[ip];
                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                        if(ip >= 0){
                                                                                                                            op = code[ip];
                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                            if(ip >= 0){
                                                                                                                                op = code[ip];
                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                if(ip >= 0){
                                                                                                                                    op = code[ip];
                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                    if(ip >= 0){
                                                                                                                                        op = code[ip];
                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                        if(ip >= 0){
                                                                                                                                            op = code[ip];
                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                            if(ip >= 0){
                                                                                                                                                op = code[ip];
                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                if(ip >= 0){
                                                                                                                                                    op = code[ip];
                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                    if(ip >= 0){
                                                                                                                                                        op = code[ip];
                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                        if(ip >= 0){
                                                                                                                                                            op = code[ip];
                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                op = code[ip];
                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                    op = code[ip];
                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                        op = code[ip];
                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                            op = code[ip];
                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                                    if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                                        op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                                        ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                                        if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                                            op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                                            ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                                            if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                                                op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                                                ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                                                if(ip >= 0){
                                                                                                                                                                                                                                                                                                                                                                                                                                    op = code[ip];
                                                                                                                                                                                                                                                                                                                                                                                                                                    ip = op.apply(fiber, ip, bp);
                                                                                                                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                                }
                                                                                                                                                                                                                                            }
                                                                                                                                                                                                                                        }
                                                                                                                                                                                                                                    }
                                                                                                                                                                                                                                }
                                                                                                                                                                                                                            }
                                                                                                                                                                                                                        }
                                                                                                                                                                                                                    }
                                                                                                                                                                                                                }
                                                                                                                                                                                                            }
                                                                                                                                                                                                        }
                                                                                                                                                                                                    }
                                                                                                                                                                                                }
                                                                                                                                                                                            }
                                                                                                                                                                                        }
                                                                                                                                                                                    }
                                                                                                                                                                                }
                                                                                                                                                                            }
                                                                                                                                                                        }
                                                                                                                                                                    }
                                                                                                                                                                }
                                                                                                                                                            }
                                                                                                                                                        }
                                                                                                                                                    }
                                                                                                                                                }
                                                                                                                                            }
                                                                                                                                        }
                                                                                                                                    }
                                                                                                                                }
                                                                                                                            }
                                                                                                                        }
                                                                                                                    }
                                                                                                                }
                                                                                                            }
                                                                                                        }
                                                                                                    }
                                                                                                }
                                                                                            }
                                                                                        }
                                                                                    }
                                                                                }
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }catch(Throwable t){
                    ChipmunkException ex;
                    if(t instanceof Uncatchable u){
                        throw u;
                    }else if(t instanceof ChipmunkException e){
                        frame.ip = ip; // Save the current frame IP before populating stack trace
                        e.populateStackTrace();
                        ex = e;
                    }else{
                        var e = new ChipmunkException(fiber, t.getMessage(), t);
                        frame.ip = ip; // Save the current frame IP before populating stack trace
                        e.populateStackTrace();
                        ex = e;
                    }
                    var handled = false;
                    while(!handled){
                        for(var block : frame.method.exceptionTable()){
                            if(block.beginIp() <= ip && ip < block.endIp()){
                                var ptr = fiber.vm().heap().allocateAndWrite(t);
                                if(ptr == Value.NULL_PTR_VALUE){
                                    throw new HeapOverflowError(fiber, "Heap overflow occured while handling exception " + t);
                                }
                                fiber.stack[frame.bp + block.exceptionLocalIndex()] = ptr;
                                frame.ip = block.catchIp();
                                ip = Fiber.RETURN_SIGNAL;
                                handled = true;
                            }
                        }

                        if(!handled && fiber.callStackDepth() > 1){
                            fiber.popFrame();
                            frame = fiber.currentFrame();
                            ip = frame.ip;
                        }else{
                            // Handled or there are no more stack frames to unwind
                            break;
                        }
                    }
                    if(!handled){
                        throw ex;
                    }
                }
            }
        }

        if(!fiber.completed()){
            enqueue(fiber);
        }else{
            if(fiber.isBlocking()){
                fiber.unblockOther();
            }
            fiber.fillCompletion();
        }

    }

    public final int invokeMethod(CMethod method, Fiber fiber, int ip, int bp, int sp){
        var callingFrame = fiber.currentFrame();
        //System.out.println("Calling frame before invoking " + method.name() + ": " + fiber.vm().dumpStack(fiber, bp, 5));
        callingFrame.ip = ip + 1; // Resume at next instruction following this one
        fiber.pushCallFrame(method, bp + sp - method.argCount());
        // This causes the interpreter to transfer control to the outer interpreter loop, where it will reset ip & bp
        // and transfer control to the newly called method.
        return Fiber.RETURN_SIGNAL;
    }

    protected double[] frameState(Fiber fiber, int bp, int sp){
        var copy = new double[bp + sp];
        System.arraycopy(fiber.stack, bp, copy, 0, bp + sp);
        return copy;
    }

    public String dumpStack(Fiber fiber, int bp, int sp){
        var frameState = frameState(fiber, bp, sp);
        var builder = new StringBuilder();
        builder.append('[');
        for(int i = 0; i < frameState.length; i++){
            if(Value.isPointer(frameState[i])){
                builder.append(Value.pointerToString(frameState[i]));
            }else{
                builder.append(frameState[i]);
            }
            if(i < frameState.length - 1){
                builder.append(", ");
            }
        }
        builder.append(']');
        return builder.toString();
    }

    /**
     * Request a preemptive yield. This can be called by any thread.
     */
    public void yield(){
        yieldRequested = true;
    }

    /**
     * Check if a yield has been requested already or not. This can be called by any thread.
     * @return true if yield requested (and has not yet occured), false otherwise.
     */
    public boolean isYieldRequested(){
        return yieldRequested;
    }

    public ModuleLoader moduleLoader(){
        return moduleLoader;
    }

    @AllowChipmunkLinkage
    public ChipmunkModule getModule(String name){
        try {
            var module = modules.get(name);
            if(module != null){
                return module;
            }else{
                module = moduleLoader.load(name, bin -> new BinaryLoader(linker).loadModule(heap, bin));
                if(module instanceof NativeModule nModule){
                    nModule.registerTypeBindings(linker.binding());
                }
            }

            if(module == null){
                throw new RuntimeException("Module " + name + " not found");
            }

            modules.put(name, module);

            if(module instanceof CModule cModule){
                var ptr = heap.allocateAndWrite(cModule);
                cModule.selfPtr(ptr);

                // Note: All sorts of funkiness can happen with import cycles between modules. That won't cause a runtime
                // error in and of itself, but may result in null errors because of module values being read before their
                // initializer runs. This is intentional.

                // Do imports before this module initializer runs so that their initializers get queued ahead of ours
                // if they're not already initialized. Also block the currently running fiber until the initializer completes.
                for(var imp : cModule.imports()){
                    var field = cModule.getField("$" + imp.name().replace('.', '_'));
                    var impModule = getModule(imp.name());
                    cModule.getFields()[field] = switch (impModule){
                        case CModule impCModule -> impCModule.selfPtr();
                        default -> heap.allocateAndWrite(impModule);
                    };
                }

                var init = cModule.getMethod("$module_init$");
                if(init != null && !cModule.isInitialized()){
                    Fiber initFiber;
                    if(currentFiber == null){
                        // This is a new script instance, and in this case, the import before this one will be the last
                        // fiber in the queue
                        var priorFiber = fibers.peekLast();
                        initFiber = spawnFiber(init, cModule.selfPtr(), heap.allocateAndWrite(this));
                        if(priorFiber != null){
                            priorFiber.blockOther(initFiber);
                            this.yield();
                        }
                    }else{
                        // This is called mid-run, so block the currently executing fiber until the initializer runs
                        initFiber = spawnFiber(init, cModule.selfPtr(), heap.allocateAndWrite(this));
                        initFiber.blockOther(currentFiber);
                        this.yield();
                    }
                }
                cModule.markInitialized();
            }
            return module;
        } catch (IOException | BinaryFormatException e) {
            throw new ChipmunkException(currentFiber, "Error while getting module " + name, e);
        }
    }

    public void entryPoint(EntryPoint entryPoint){
        this.entryPoint = entryPoint;
    }

    public EntryPoint entryPoint(){
        return entryPoint;
    }

    public Linker linker(){
        return linker;
    }

    public Object toHostValue(double v){
        if(Value.isPointer(v)){
            if(Value.NULL_PTR_VALUE == v){
                return null;
            }else{
                return heap.read(v);
            }
        }else{
            return v;
        }
    }

    public double fromHostValue(Object v){
        return switch (v){
            case Double d -> d;
            case null -> Value.NULL_PTR_VALUE;
            case HostCObject cObj -> {
                if(Value.isNullPointer(cObj.selfPtr())){
                    cObj.selfPtr(heap.allocateAndWrite(cObj));
                }
                yield cObj.selfPtr();
            }
            default -> heap.allocateAndWrite(v);
        };
    }

    private boolean checkYield(){
        return yieldRequested;
    }

    private boolean checkAndClearYield(){
        if(yieldRequested){
            yieldRequested = false;
            return true;
        }
        return false;
    }

    public String typeName(double ptr){
        return typeName(heap.read(ptr));
    }

    public String typeName(Object t){
        return switch (t){
            case null -> "null";
            case CObject ins -> ((CClass) heap.read(ins.storage()[0])).name();
            case CClass c -> c.name();
            case CModule m -> m.name();
            default -> t.getClass().getName();
        };
    }
}
