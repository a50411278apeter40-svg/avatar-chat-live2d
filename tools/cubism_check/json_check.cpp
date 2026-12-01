#include <cstdio>
#include <cstdlib>
#include <vector>
#include "Utils/CubismJson.hpp"
#include "CubismFramework.hpp"
using namespace Live2D::Cubism::Framework;
using namespace Live2D::Cubism::Framework::Utils;
class A : public ICubismAllocator { public:
  void* Allocate(const csmSizeType s){return malloc(s);} void Deallocate(void*p){free(p);}
  void* AllocateAligned(const csmSizeType s,const csmUint32 a){void*p=nullptr; posix_memalign(&p,a<sizeof(void*)?sizeof(void*):a,s); return p;} void DeallocateAligned(void*p){free(p);} };
static void LogF(const char* m){ printf("%s", m); }
int main(int argc,char**argv){
  static A alloc; CubismFramework::Option opt; opt.LogFunction=LogF; opt.LoggingLevel=CubismFramework::Option::LogLevel_Verbose;
  CubismFramework::StartUp(&alloc,&opt); CubismFramework::Initialize();
  FILE*f=fopen(argv[1],"rb"); fseek(f,0,SEEK_END); long n=ftell(f); fseek(f,0,SEEK_SET); std::vector<unsigned char> b(n); fread(b.data(),1,n,f); fclose(f);
  CubismJson* j=CubismJson::Create(b.data(),(csmSizeInt)n);
  if(!j){ printf("파싱 실패\n"); return 2; }
  printf("파싱 성공\n"); return 0; }
#include "Rendering/CubismRenderer.hpp"
namespace Live2D { namespace Cubism { namespace Framework { namespace Rendering { void CubismRenderer::StaticRelease() {} } } } }
