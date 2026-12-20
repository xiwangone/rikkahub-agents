// Link-time OpenCL stub. Android does not ship libOpenCL.so in the NDK sysroot,
// so the OpenCL backend links against this stub (SONAME libOpenCL.so) and the
// dynamic loader binds it to the vendor driver library at runtime. The stub
// itself is excluded from the APK (see llama-cpp/build.gradle.kts) and these
// bodies are never executed.
#include <cstddef>
#include "CL/cl.h"

extern "C" cl_int clGetPlatformIDs(cl_uint, cl_platform_id *, cl_uint *) { return 0; }
extern "C" cl_int clGetPlatformInfo(cl_platform_id, cl_platform_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetDeviceIDs(cl_platform_id, cl_device_type, cl_uint, cl_device_id *, cl_uint *) { return 0; }
extern "C" cl_int clGetDeviceInfo(cl_device_id, cl_device_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clCreateSubDevices(cl_device_id, const cl_device_partition_property *, cl_uint, cl_device_id *, cl_uint *) { return 0; }
extern "C" cl_int clRetainDevice(cl_device_id) { return 0; }
extern "C" cl_int clReleaseDevice(cl_device_id) { return 0; }
extern "C" cl_int clSetDefaultDeviceCommandQueue(cl_context, cl_device_id, cl_command_queue) { return 0; }
extern "C" cl_int clGetDeviceAndHostTimer(cl_device_id, cl_ulong*, cl_ulong*) { return 0; }
extern "C" cl_int clGetHostTimer(cl_device_id, cl_ulong *) { return 0; }
extern "C" cl_context clCreateContext(const cl_context_properties *, cl_uint, const cl_device_id *, void (CL_CALLBACK * pfn_notify)(const char *, const void *, size_t, void * user_data), void *, cl_int *) { return 0; }
extern "C" cl_context clCreateContextFromType(const cl_context_properties *, cl_device_type, void (CL_CALLBACK * pfn_notify)(const char *, const void *, size_t, void * user_data), void *, cl_int *) { return 0; }
extern "C" cl_int clRetainContext(cl_context) { return 0; }
extern "C" cl_int clReleaseContext(cl_context) { return 0; }
extern "C" cl_int clGetContextInfo(cl_context, cl_context_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clSetContextDestructorCallback(cl_context, void (CL_CALLBACK* pfn_notify)(cl_context, void* user_data), void*) { return 0; }
extern "C" cl_command_queue clCreateCommandQueueWithProperties(cl_context, cl_device_id, const cl_queue_properties *, cl_int *) { return 0; }
extern "C" cl_int clRetainCommandQueue(cl_command_queue) { return 0; }
extern "C" cl_int clReleaseCommandQueue(cl_command_queue) { return 0; }
extern "C" cl_int clGetCommandQueueInfo(cl_command_queue, cl_command_queue_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_mem clCreateBuffer(cl_context, cl_mem_flags, size_t, void *, cl_int *) { return 0; }
extern "C" cl_mem clCreateSubBuffer(cl_mem, cl_mem_flags, cl_buffer_create_type, const void *, cl_int *) { return 0; }
extern "C" cl_mem clCreateImage(cl_context, cl_mem_flags, const cl_image_format *, const cl_image_desc *, void *, cl_int *) { return 0; }
extern "C" cl_mem clCreatePipe(cl_context, cl_mem_flags, cl_uint, cl_uint, const cl_pipe_properties *, cl_int *) { return 0; }
extern "C" cl_mem clCreateBufferWithProperties(cl_context, const cl_mem_properties *, cl_mem_flags, size_t, void *, cl_int *) { return 0; }
extern "C" cl_mem clCreateImageWithProperties(cl_context, const cl_mem_properties *, cl_mem_flags, const cl_image_format *, const cl_image_desc *, void *, cl_int *) { return 0; }
extern "C" cl_int clRetainMemObject(cl_mem) { return 0; }
extern "C" cl_int clReleaseMemObject(cl_mem) { return 0; }
extern "C" cl_int clGetSupportedImageFormats(cl_context, cl_mem_flags, cl_mem_object_type, cl_uint, cl_image_format *, cl_uint *) { return 0; }
extern "C" cl_int clGetMemObjectInfo(cl_mem, cl_mem_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetImageInfo(cl_mem, cl_image_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetPipeInfo(cl_mem, cl_pipe_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clSetMemObjectDestructorCallback(cl_mem, void (CL_CALLBACK * pfn_notify)(cl_mem, void * user_data), void *) { return 0; }
extern "C" void * clSVMAlloc(cl_context, cl_svm_mem_flags, size_t, cl_uint) { return nullptr; }
extern "C" void clSVMFree(cl_context, void *) { }
extern "C" cl_sampler clCreateSamplerWithProperties(cl_context, const cl_sampler_properties *, cl_int *) { return 0; }
extern "C" cl_int clRetainSampler(cl_sampler) { return 0; }
extern "C" cl_int clReleaseSampler(cl_sampler) { return 0; }
extern "C" cl_int clGetSamplerInfo(cl_sampler, cl_sampler_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_program clCreateProgramWithSource(cl_context, cl_uint, const char **, const size_t *, cl_int *) { return 0; }
extern "C" cl_program clCreateProgramWithBinary(cl_context, cl_uint, const cl_device_id *, const size_t *, const unsigned char **, cl_int *, cl_int *) { return 0; }
extern "C" cl_program clCreateProgramWithBuiltInKernels(cl_context, cl_uint, const cl_device_id *, const char *, cl_int *) { return 0; }
extern "C" cl_program clCreateProgramWithIL(cl_context, const void*, size_t, cl_int*) { return 0; }
extern "C" cl_int clRetainProgram(cl_program) { return 0; }
extern "C" cl_int clReleaseProgram(cl_program) { return 0; }
extern "C" cl_int clBuildProgram(cl_program, cl_uint, const cl_device_id *, const char *, void (CL_CALLBACK * pfn_notify)(cl_program, void * user_data), void *) { return 0; }
extern "C" cl_int clCompileProgram(cl_program, cl_uint, const cl_device_id *, const char *, cl_uint, const cl_program *, const char **, void (CL_CALLBACK * pfn_notify)(cl_program, void * user_data), void *) { return 0; }
extern "C" cl_program clLinkProgram(cl_context, cl_uint, const cl_device_id *, const char *, cl_uint, const cl_program *, void (CL_CALLBACK * pfn_notify)(cl_program, void * user_data), void *, cl_int *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_2_2_DEPRECATED cl_int clSetProgramReleaseCallback(cl_program, void (CL_CALLBACK * pfn_notify)(cl_program, void * user_data), void *) { return 0; }
extern "C" cl_int clSetProgramSpecializationConstant(cl_program, cl_uint, size_t, const void*) { return 0; }
extern "C" cl_int clUnloadPlatformCompiler(cl_platform_id) { return 0; }
extern "C" cl_int clGetProgramInfo(cl_program, cl_program_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetProgramBuildInfo(cl_program, cl_device_id, cl_program_build_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_kernel clCreateKernel(cl_program, const char *, cl_int *) { return 0; }
extern "C" cl_int clCreateKernelsInProgram(cl_program, cl_uint, cl_kernel *, cl_uint *) { return 0; }
extern "C" cl_kernel clCloneKernel(cl_kernel, cl_int*) { return 0; }
extern "C" cl_int clRetainKernel(cl_kernel) { return 0; }
extern "C" cl_int clReleaseKernel(cl_kernel) { return 0; }
extern "C" cl_int clSetKernelArg(cl_kernel, cl_uint, size_t, const void *) { return 0; }
extern "C" cl_int clSetKernelArgSVMPointer(cl_kernel, cl_uint, const void *) { return 0; }
extern "C" cl_int clSetKernelExecInfo(cl_kernel, cl_kernel_exec_info, size_t, const void *) { return 0; }
extern "C" cl_int clGetKernelInfo(cl_kernel, cl_kernel_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetKernelArgInfo(cl_kernel, cl_uint, cl_kernel_arg_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetKernelWorkGroupInfo(cl_kernel, cl_device_id, cl_kernel_work_group_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clGetKernelSubGroupInfo(cl_kernel, cl_device_id, cl_kernel_sub_group_info, size_t, const void*, size_t, void*, size_t*) { return 0; }
extern "C" cl_int clWaitForEvents(cl_uint, const cl_event *) { return 0; }
extern "C" cl_int clGetEventInfo(cl_event, cl_event_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_event clCreateUserEvent(cl_context, cl_int *) { return 0; }
extern "C" cl_int clRetainEvent(cl_event) { return 0; }
extern "C" cl_int clReleaseEvent(cl_event) { return 0; }
extern "C" cl_int clSetUserEventStatus(cl_event, cl_int) { return 0; }
extern "C" cl_int clSetEventCallback(cl_event, cl_int, void (CL_CALLBACK * pfn_notify)(cl_event, cl_int, void * user_data), void *) { return 0; }
extern "C" cl_int clGetEventProfilingInfo(cl_event, cl_profiling_info, size_t, void *, size_t *) { return 0; }
extern "C" cl_int clFlush(cl_command_queue) { return 0; }
extern "C" cl_int clFinish(cl_command_queue) { return 0; }
extern "C" cl_int clEnqueueReadBuffer(cl_command_queue, cl_mem, cl_bool, size_t, size_t, void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueReadBufferRect(cl_command_queue, cl_mem, cl_bool, const size_t *, const size_t *, const size_t *, size_t, size_t, size_t, size_t, void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueWriteBuffer(cl_command_queue, cl_mem, cl_bool, size_t, size_t, const void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueWriteBufferRect(cl_command_queue, cl_mem, cl_bool, const size_t *, const size_t *, const size_t *, size_t, size_t, size_t, size_t, const void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueFillBuffer(cl_command_queue, cl_mem, const void *, size_t, size_t, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueCopyBuffer(cl_command_queue, cl_mem, cl_mem, size_t, size_t, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueCopyBufferRect(cl_command_queue, cl_mem, cl_mem, const size_t *, const size_t *, const size_t *, size_t, size_t, size_t, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueReadImage(cl_command_queue, cl_mem, cl_bool, const size_t *, const size_t *, size_t, size_t, void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueWriteImage(cl_command_queue, cl_mem, cl_bool, const size_t *, const size_t *, size_t, size_t, const void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueFillImage(cl_command_queue, cl_mem, const void *, const size_t *, const size_t *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueCopyImage(cl_command_queue, cl_mem, cl_mem, const size_t *, const size_t *, const size_t *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueCopyImageToBuffer(cl_command_queue, cl_mem, cl_mem, const size_t *, const size_t *, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueCopyBufferToImage(cl_command_queue, cl_mem, cl_mem, size_t, const size_t *, const size_t *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" void * clEnqueueMapBuffer(cl_command_queue, cl_mem, cl_bool, cl_map_flags, size_t, size_t, cl_uint, const cl_event *, cl_event *, cl_int *) { return nullptr; }
extern "C" void * clEnqueueMapImage(cl_command_queue, cl_mem, cl_bool, cl_map_flags, const size_t *, const size_t *, size_t *, size_t *, cl_uint, const cl_event *, cl_event *, cl_int *) { return nullptr; }
extern "C" cl_int clEnqueueUnmapMemObject(cl_command_queue, cl_mem, void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueMigrateMemObjects(cl_command_queue, cl_uint, const cl_mem *, cl_mem_migration_flags, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueNDRangeKernel(cl_command_queue, cl_kernel, cl_uint, const size_t *, const size_t *, const size_t *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueNativeKernel(cl_command_queue, void (CL_CALLBACK * user_func)(void *), void *, size_t, cl_uint, const cl_mem *, const void **, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueMarkerWithWaitList(cl_command_queue, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueBarrierWithWaitList(cl_command_queue, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueSVMFree(cl_command_queue, cl_uint, void * svm_pointers[], void (CL_CALLBACK * pfn_free_func)(cl_command_queue, cl_uint, void * svm_pointers[], void * user_data), void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueSVMMemcpy(cl_command_queue, cl_bool, void *, const void *, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueSVMMemFill(cl_command_queue, void *, const void *, size_t, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueSVMMap(cl_command_queue, cl_bool, cl_map_flags, void *, size_t, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueSVMUnmap(cl_command_queue, void *, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" cl_int clEnqueueSVMMigrateMem(cl_command_queue, cl_uint, const void **, const size_t *, cl_mem_migration_flags, cl_uint, const cl_event *, cl_event *) { return 0; }
extern "C" void * clGetExtensionFunctionAddressForPlatform(cl_platform_id, const char *) { return nullptr; }
extern "C" cl_int clSetCommandQueueProperty(cl_command_queue, cl_command_queue_properties, cl_bool, cl_command_queue_properties *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED cl_mem clCreateImage2D(cl_context, cl_mem_flags, const cl_image_format *, size_t, size_t, size_t, void *, cl_int *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED cl_mem clCreateImage3D(cl_context, cl_mem_flags, const cl_image_format *, size_t, size_t, size_t, size_t, size_t, void *, cl_int *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED cl_int clEnqueueMarker(cl_command_queue, cl_event *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED cl_int clEnqueueWaitForEvents(cl_command_queue, cl_uint, const cl_event *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED cl_int clEnqueueBarrier(cl_command_queue) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED cl_int clUnloadCompiler(void) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_1_DEPRECATED void * clGetExtensionFunctionAddress(const char *) { return nullptr; }
extern "C" CL_API_PREFIX__VERSION_1_2_DEPRECATED cl_command_queue clCreateCommandQueue(cl_context, cl_device_id, cl_command_queue_properties, cl_int *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_2_DEPRECATED cl_sampler clCreateSampler(cl_context, cl_bool, cl_addressing_mode, cl_filter_mode, cl_int *) { return 0; }
extern "C" CL_API_PREFIX__VERSION_1_2_DEPRECATED cl_int clEnqueueTask(cl_command_queue, cl_kernel, cl_uint, const cl_event *, cl_event *) { return 0; }
