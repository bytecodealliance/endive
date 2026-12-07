(module
  ;; Branches that leave values below the target label, where the target has params.
  ;; A branch to a block keeps its results, a branch to a loop keeps its params.

  (tag $e)

  (func (export "block_br") (result i32)
    i32.const 7
    i32.const 1
    block (param i32)
      drop
      i32.const 99
      br 0
    end)

  (func (export "block_br_if") (param i32) (result i32)
    i32.const 7
    i32.const 1
    block (param i32)
      drop
      i32.const 99
      local.get 0
      br_if 0
      drop
    end)

  (func (export "block_br_table") (param i32) (result i32)
    i32.const 7
    i32.const 1
    block (param i32)
      block (param i32)
        drop
        i32.const 99
        local.get 0
        br_table 0 1
      end
    end)

  (func (export "if_br") (param i32) (result i32)
    i32.const 7
    i32.const 1
    local.get 0
    if (param i32)
      drop
      i32.const 99
      br 0
    else
      drop
    end)

  (func (export "catch_to_block") (result i32)
    i32.const 7
    i32.const 1
    block (param i32)
      drop
      i32.const 99
      try_table (catch_all 0)
        throw $e
      end
      drop
    end)

  (func (export "loop_br_if") (result i32)
    (local i32)
    i32.const 7
    i32.const 0
    loop (param i32) (result i32)
      local.set 0
      i32.const 1000
      local.get 0
      i32.const 1
      i32.add
      local.tee 0
      local.get 0
      i32.const 3
      i32.lt_u
      br_if 0
      local.set 0
      drop
      local.get 0
    end
    i32.add)

  ;; Reduced from LLVM multi-value output (bytecodealliance/endive#347)
  (func $mix (param i32 i32 i32 i32) (result i32)
    local.get 0
    i32.const 1000
    i32.mul
    local.get 1
    i32.const 100
    i32.mul
    i32.add
    local.get 2
    i32.const 10
    i32.mul
    i32.add
    local.get 3
    i32.add)

  (func (export "nested") (param i32 i32 i32 i32 f64) (result i32)
    (local i32 i32 i32 i32 i32 i32 i32)
    block (result i32)
      local.get 0
      i64.const 37
      local.get 0
      i32.const 144
      block (param i32)
        block (param i32) (result i32)
          block (param i32)
            block (param i32) (result i32)
              block (param i32)
                if
                  local.get 2
                  local.get 0
                  local.get 4
                  local.get 0
                  br_if 1
                  br 3
                end
                local.get 0
                br 1
              end
              local.get 2
              local.get 5
              local.get 0
              local.get 0
              call $mix
            end
            br 1
          end
          i32.const 0
        end
        block
          local.get 0
          i32.const 144
          i32.eq
          if
          end
          local.get 5
          i32.const 1
          i32.shl
          local.set 5
          local.get 7
          br_if 1
        end
        br 1
      end
      unreachable
    end)
)
