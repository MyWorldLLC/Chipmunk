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

package chipmunk

import chipmunk.compiler.ChipmunkCompiler
import chipmunk.compiler.ChipmunkDisassembler
import chipmunk.compiler.ChipmunkSource
import chipmunk.compiler.Compilation
import chipmunk.modules.TestModule
import chipmunk.modules.imports.JvmImportModule
import chipmunk.vm.ChipmunkScript
import chipmunk.vm.ChipmunkVM
import chipmunk.vm.ModuleLoader
import chipmunk.vm.hazel.EntryPoint
import spock.lang.Specification

class ChipmunkSpecification extends Specification {

    ChipmunkVM vm = new ChipmunkVM()
    ChipmunkCompiler compiler = new ChipmunkCompiler()

    def compileAndRun(String scriptName, boolean disassembleOnException = true){
        return compileAndRunWithArgs(scriptName, null, disassembleOnException)
    }

    def compileAndRunWithArgs(String scriptName, List args = null, boolean disassembleOnException = true){
        ModuleLoader loader = vm.rootLoader()

        loader.registerNativeFactory(JvmImportModule.IMPORT_MODULE_NAME, { new JvmImportModule()})
        loader.registerNativeFactory(TestModule.TEST_MODULE_NAME, { new TestModule() })

        compiler.setModuleLoader(loader)

        Compilation compilation = new Compilation()
        compilation.getSources().add(new ChipmunkSource(getClass().getResourceAsStream(scriptName), scriptName))

        // TODO - native modules registration
        var modules = compiler.compile(compilation)
        def script = vm.compileScript(modules)
        script.setEntryPoint(new EntryPoint("test", "main"))

        def argArray = args != null ? args.toArray() : null

        if(!disassembleOnException){
            return runToCompletion(script, argArray)
        }else{
            try{
                //throw new Exception()
                return runToCompletion(script, argArray)
            }catch(Throwable e){

                for(def binaryModule : modules){
                    println(ChipmunkDisassembler.disassemble(binaryModule))
                }

                def sw = new StringWriter()
                e.printStackTrace(new PrintWriter(sw))
                println(sw.toString())

                throw e
            }
        }
    }

    def runToCompletion(ChipmunkScript script, Object[] argArray){
        def result
        while(script.getStatus() != ChipmunkScript.Status.EXITED){
            if(argArray == null) {
                result = script.run().orElse(null)
            }else{
                result = script.run(argArray).orElse(null)
            }
        }
        return result
    }
}
