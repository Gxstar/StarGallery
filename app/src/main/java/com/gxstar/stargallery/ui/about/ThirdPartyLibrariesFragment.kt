package com.gxstar.stargallery.ui.about

import android.content.Intent
import androidx.core.net.toUri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.gxstar.stargallery.ui.common.constrainContentMaxWidth
import com.gxstar.stargallery.databinding.FragmentThirdPartyLibrariesBinding
import com.gxstar.stargallery.databinding.ItemLibraryBinding
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class ThirdPartyLibrariesFragment : Fragment() {

    private var _binding: FragmentThirdPartyLibrariesBinding? = null
    private val binding get() = _binding!!

    private val libraries = listOf(
        Library("Glide", "图片加载和缓存", "https://github.com/bumptech/glide", "Apache-2.0"),
        Library("ZoomImage", "高性能图片缩放查看", "https://github.com/panpf/zoomimage", "Apache-2.0"),
        Library("ExoPlayer (Media3)", "视频播放", "https://github.com/androidx/media", "Apache-2.0"),
        Library("metadata-extractor", "EXIF 元数据读取", "https://github.com/drewnoakes/metadata-extractor", "Apache-2.0"),
        Library("Room", "本地数据库", "https://developer.android.com/training/data-storage/room", "Apache-2.0"),
        Library("Hilt", "依赖注入", "https://developer.android.com/training/dependency-injection/hilt-android", "Apache-2.0"),
        Library("Navigation Component", "页面导航", "https://developer.android.com/guide/navigation", "Apache-2.0"),
        Library("drag-select-recyclerview", "拖动多选", "https://github.com/afollestad/drag-select-recyclerview", "Apache-2.0"),
        Library("FastScroller", "快速滚动条", "https://github.com/zhanghai/MaterialFastScroll", "Apache-2.0"),
        Library("Biometric", "生物识别认证", "https://developer.android.com/jetpack/androidx/releases/biometric", "Apache-2.0"),
        Library("LeakCanary", "内存泄漏检测", "https://github.com/square/leakcanary", "Apache-2.0"),
        Library("Kotlinx Coroutines", "异步协程框架", "https://github.com/Kotlin/kotlinx.coroutines", "Apache-2.0")
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentThirdPartyLibrariesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.root.constrainContentMaxWidth()

        binding.toolbar.setNavigationOnClickListener {
            findNavController().navigateUp()
        }

        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = LibraryAdapter(libraries) { library ->
            // 打开链接
            val intent = Intent(Intent.ACTION_VIEW, library.url.toUri())
            startActivity(intent)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    data class Library(
        val name: String,
        val description: String,
        val url: String,
        val license: String
    )

    class LibraryAdapter(
        private val libraries: List<Library>,
        private val onItemClick: (Library) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<LibraryAdapter.ViewHolder>() {

        class ViewHolder(val binding: ItemLibraryBinding) :
            androidx.recyclerview.widget.RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemLibraryBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val library = libraries[position]
            holder.binding.tvName.text = library.name
            holder.binding.tvDescription.text = library.description
            holder.binding.tvLicense.text = library.license
            holder.itemView.setOnClickListener { onItemClick(library) }
        }

        override fun getItemCount() = libraries.size
    }
}